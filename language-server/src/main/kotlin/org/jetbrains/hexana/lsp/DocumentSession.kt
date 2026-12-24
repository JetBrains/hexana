package org.jetbrains.hexana.lsp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.io.asLargeBytes
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.lsp.jsonrpc.RpcCodes
import org.jetbrains.hexana.lsp.jsonrpc.RpcException
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderKind
import org.jetbrains.hexana.providers.MAX_BINARY_WINDOW_BYTES
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

/** An application failure: JSON-RPC -32803 RequestFailed with `data: {kind, message}`. */
class RequestFailed(val kind: String, message: String) : RpcException(
    RpcCodes.REQUEST_FAILED,
    message,
    buildJsonObject {
        put("kind", kind)
        put("message", message)
    },
)

/** What identifies the file a document was opened on: size, modification time and the file system's key. */
internal data class FileStamp(val size: Long, val modified: FileTime, val fileKey: Any?) {
    companion object {
        /** The stamp of [path] now; throws [NoSuchFileException] when it is gone. */
        fun of(path: Path): FileStamp {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
            return FileStamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey())
        }
    }
}

/**
 * The mapped bytes of a document and everything derived from them. Dropped as a whole when the
 * mapping is released (idle release, change, close): the provider and the descriptors read the
 * mapping, so none of them may outlive it.
 */
internal class Generation(val source: LargeBytes, val mapping: SegmentFileBytes?) {
    var provider: Deferred<BinaryProvider>? = null
    val groups = HashMap<Int, Shared<List<GroupedTableTabDescriptor>>>()
    val tabMemo = HashMap<String, Shared<List<JsonObject>>>()

    /** Resolved tables by tab id, for `hexana/tableRows`. */
    val tables = ConcurrentHashMap<String, TableTabDescriptor>()
}

/** A memoized computation and the number of requests waiting for it, guarded by the session lock. */
internal class Shared<T>(val deferred: Deferred<T>) {
    var waiters = 0
}

/**
 * One open document: its path, the file it was opened on, the current [Generation] and the
 * per-document dispatchers. All state changes happen under [lock], which is never held across a
 * suspension point or a mapped-memory access.
 *
 * Release (idle or on change) happens only when no request or computation is in flight, so it never
 * pulls a mapping from under a reader and never makes a reader wait. Close releases at once: a
 * computation that touches the mapping afterwards gets [IllegalStateException], not a crash.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class DocumentSession(
    val docId: String,
    val path: Path,
    val fileName: String,
    val kind: BinaryProviderKind,
    private val opened: FileStamp,
    firstGeneration: Generation,
    private val server: ServerServices,
    parentJob: Job,
) {
    private val lock = Any()
    private var generation: Generation? = firstGeneration
    private var inFlight = 0
    private var lastActivity = System.nanoTime()
    private var closed = false

    /** The failure every later request gets once the file changed or went away. */
    @Volatile
    private var staleFailure: RequestFailed? = null

    private val requestJobs = ConcurrentHashMap.newKeySet<Job>()
    private val knownRowCounts = ConcurrentHashMap<String, Int>()

    val fileSize: Long get() = opened.size
    val tabsContext = TableTabsContext(fileName = fileName)

    /** Tab, structure and row work: at most two at a time per document. Byte reads use [Dispatchers.IO]. */
    val tabDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(2)

    val scope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Default)

    init {
        val policy = server.config.idleRelease
        if (policy.enabled) {
            scope.launch {
                val tick = (policy.quietMillis / 4).coerceIn(10, 1_000)
                while (isActive) {
                    delay(tick)
                    releaseIfIdle(policy.quietMillis)
                }
            }
        }
    }

    // ---- request tracking ------------------------------------------------------------------------

    /**
     * Runs a document request: registers its job for close, fails fast on a stale or closed document,
     * checks the file, and turns faults on the mapping into `fileChanged` / `documentNotFound`.
     */
    suspend fun <T> request(block: suspend () -> T): T {
        val job = currentCoroutineContext().job
        requestJobs += job
        try {
            return track {
                staleFailure?.let { throw it }
                if (server.config.checkFileOnEachRequest) checkFile()
                guardMapped { block() }
            }
        } finally {
            requestJobs -= job
        }
    }

    /** Counts [block] as in flight, so no idle release happens while it runs. */
    suspend fun <T> track(block: suspend () -> T): T {
        synchronized(lock) {
            if (closed) throw documentNotFound()
            inFlight++
        }
        try {
            return block()
        } finally {
            synchronized(lock) {
                inFlight--
                lastActivity = System.nanoTime()
            }
        }
    }

    /** Maps the failures of mapped-memory access to the protocol's error kinds. */
    suspend fun <T> guardMapped(block: suspend () -> T): T {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            throw e
        } catch (e: InternalError) {
            // A page past the end of a file truncated after mapping: SIGBUS, reported as InternalError.
            onFault()
            throw staleFailure ?: fileChanged("the file changed while it was being read")
        } catch (e: IllegalStateException) {
            if (isClosed()) throw documentNotFound()
            staleFailure?.let { throw it }
            throw e
        }
    }

    fun isClosed(): Boolean = synchronized(lock) { closed }

    /** The failure a stale or closed document answers with, or `null` when it is live. */
    fun deadFailure(): RpcException? = if (isClosed()) documentNotFound() else staleFailure

    // ---- bytes ------------------------------------------------------------------------------------

    /** The current generation, remapping the file if it was released. Fails when the file changed meanwhile. */
    fun currentGeneration(): Generation {
        synchronized(lock) {
            if (closed) throw documentNotFound()
            staleFailure?.let { throw it }
            generation?.let { return it }
        }
        val stamp = statOrGone()
        if (stamp != opened) {
            markChanged(if (stamp.size < opened.size) REASON_TRUNCATED else REASON_MODIFIED)
            throw staleFailure!!
        }
        val fresh = server.mapGeneration(path, opened.size)
        synchronized(lock) {
            if (closed || staleFailure != null) {
                fresh.mapping?.close()
                throw deadFailure()!!
            }
            generation?.let {
                fresh.mapping?.close()
                return it
            }
            generation = fresh
            return fresh
        }
    }

    /** Runs [block] over the document's bytes. Never holds [lock] while reading. */
    fun <T> withBytes(block: (LargeBytes) -> T): T = block(currentGeneration().source)

    // ---- provider and tabs -------------------------------------------------------------------------

    /** The provider of the current generation, built once by [ServerConfig.providerFactory]. */
    suspend fun provider(): BinaryProvider {
        val generation = currentGeneration()
        val deferred = synchronized(lock) {
            generation.provider?.takeUnless { it.isFailedOrCancelled() } ?: scope.async(tabDispatcher) {
                track { server.buildProvider(this@DocumentSession, generation.source) }
            }.also { generation.provider = it }
        }
        return deferred.await()
    }

    // ---- parse gate ---------------------------------------------------------------------------------

    /**
     * The `hexana/structure` computation, the first thing that forces the provider's parse. One per
     * document; it outlives idle release because its result does not reference the mapping.
     */
    private var gate: Deferred<JsonObject>? = null

    /** `hexana/structure`: awaits a running or successful gate, and recomputes a failed one. */
    suspend fun structure(): JsonObject {
        val deferred = synchronized(lock) { gate?.takeUnless { it.isFailedOrCancelled() } ?: startGate() }
        return deferred.await()
    }

    /**
     * Why the parse failed, for a tab-side request whose own computation threw: the gate's failure, or
     * `null` when the gate succeeded. Starts the gate when it never ran; never restarts a failed one.
     */
    suspend fun gateFailure(): Throwable? {
        val deferred = synchronized(lock) { gate ?: startGate() }
        return try {
            deferred.await()
            null
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (e: Throwable) {
            e
        }
    }

    private fun startGate(): Deferred<JsonObject> =
        scope.async(tabDispatcher) { track { guardMapped { server.computeStructure(this@DocumentSession) } } }
            .also { gate = it }

    /** `groupedTabs` of provider [providerIndex], computed once per generation. */
    suspend fun groupedTabs(providerIndex: Int): List<GroupedTableTabDescriptor> {
        val generation = currentGeneration()
        return memo(generation.groups, providerIndex) {
            val provider = provider()
            server.config.tabProviders[providerIndex].groupedTabs(provider, tabsContext)
        }
    }

    /** The memoized resolution of placeholder [placeholderId]; failures and cancellations are not kept. */
    suspend fun resolveTab(placeholderId: String, compute: suspend (Generation) -> List<JsonObject>): List<JsonObject> {
        val generation = currentGeneration()
        return memo(generation.tabMemo, placeholderId) { compute(generation) }
    }

    /** Registers a resolved table for row requests; a row count that differs from before means the file changed. */
    fun registerTable(generation: Generation, tabId: String, descriptor: TableTabDescriptor) {
        val previous = knownRowCounts.put(tabId, descriptor.rowCount)
        if (previous != null && previous != descriptor.rowCount) {
            markChanged(REASON_MODIFIED)
            throw staleFailure!!
        }
        generation.tables[tabId] = descriptor
    }

    /**
     * A memoized computation shared by every request that waits for it. It is cancelled only when its last
     * waiter is, so cancelling one request never fails another that waits for the same result.
     */
    private suspend fun <K, T> memo(map: HashMap<K, Shared<T>>, key: K, compute: suspend () -> T): T {
        val shared = synchronized(lock) {
            val entry = map[key]?.takeUnless { it.deferred.isFailedOrCancelled() }
                ?: Shared(scope.async(tabDispatcher) { track { compute() } }).also { map[key] = it }
            entry.waiters++
            entry
        }
        try {
            return shared.deferred.await()
        } catch (e: Throwable) {
            val last = synchronized(lock) {
                // A failure is not memoized; neither is a result nobody waits for any more.
                val drop = shared.deferred.isCompleted || shared.waiters == 1
                if (drop && map[key] === shared) map.remove(key)
                shared.waiters == 1
            }
            if (last && !shared.deferred.isCompleted) shared.deferred.cancel()
            throw e
        } finally {
            synchronized(lock) { shared.waiters-- }
        }
    }

    private fun Deferred<*>.isFailedOrCancelled(): Boolean = isCancelled || (isCompleted && getCompletionExceptionOrNull() != null)

    // ---- change detection and release --------------------------------------------------------------

    /** The `stat` check: a different size, time or file key marks the document changed. */
    fun checkFile() {
        val stamp = statOrGone()
        if (stamp != opened) {
            markChanged(if (stamp.size < opened.size) REASON_TRUNCATED else REASON_MODIFIED)
            throw staleFailure!!
        }
    }

    /** A watcher event for this document's path; [deleted] for a delete event. */
    fun onWatchedChange(deleted: Boolean) {
        if (deleted) {
            markGone()
            return
        }
        val stamp = try {
            FileStamp.of(path)
        } catch (_: NoSuchFileException) {
            markGone()
            return
        }
        if (stamp != opened) markChanged(if (stamp.size < opened.size) REASON_TRUNCATED else REASON_MODIFIED)
    }

    private fun statOrGone(): FileStamp = try {
        FileStamp.of(path)
    } catch (_: NoSuchFileException) {
        markGone()
        throw staleFailure!!
    }

    /** A fault while reading the mapping: find out what happened to the file. */
    private fun onFault() {
        val stamp = try {
            FileStamp.of(path)
        } catch (_: NoSuchFileException) {
            markGone()
            return
        }
        markChanged(if (stamp.size < opened.size) REASON_TRUNCATED else REASON_MODIFIED)
    }

    private fun markGone() = markStale(REASON_DELETED, RequestFailed(KIND_FILE_GONE, "The file was deleted."))

    private fun markChanged(reason: String) = markStale(reason, fileChanged("The file changed on disk ($reason)."))

    private fun markStale(reason: String, failure: RequestFailed) {
        val released = synchronized(lock) {
            if (closed || staleFailure != null) return
            staleFailure = failure
            generation.also { generation = null }
        }
        released?.mapping?.close()
        server.documentChanged(docId, reason)
    }

    private fun releaseIfIdle(quietMillis: Long) {
        val released = synchronized(lock) {
            val current = generation ?: return
            if (current.mapping == null || inFlight > 0) return
            if ((System.nanoTime() - lastActivity) / 1_000_000 < quietMillis) return
            generation = null
            current
        }
        released.mapping?.close()
    }

    /** `hexana/close`: cancels the document's requests and computations and releases the mapping now. */
    fun close(except: Job?) {
        val released = synchronized(lock) {
            if (closed) return
            closed = true
            generation.also { generation = null }
        }
        requestJobs.filter { it !== except }.forEach { it.cancel() }
        scope.cancel()
        released?.mapping?.close()
    }

    companion object {
        const val KIND_FILE_CHANGED = "fileChanged"
        const val KIND_FILE_GONE = "fileGone"
        const val REASON_MODIFIED = "modified"
        const val REASON_TRUNCATED = "truncated"
        const val REASON_DELETED = "deleted"

        fun documentNotFound(): RequestFailed = RequestFailed("documentNotFound", "No open document with this id.")

        fun fileChanged(message: String): RequestFailed = RequestFailed(KIND_FILE_CHANGED, message)

        /** The head the providers parse: the whole file up to [MAX_BINARY_WINDOW_BYTES], as in IntelliJ. */
        fun head(source: LargeBytes): CommonByteBuffer =
            if (source.size == 0L) EMPTY_BUFFER else source.window(0, minOf(source.size, MAX_BINARY_WINDOW_BYTES.toLong()).toInt())

        private val EMPTY_BUFFER: CommonByteBuffer get() = ByteBuffer.allocate(0).toCommonByteBuffer()

        /** The bytes of a zero-length file, which is never mapped. */
        val EMPTY_SOURCE: LargeBytes get() = EMPTY_BUFFER.asLargeBytes()
    }
}

/** What a [DocumentSession] needs from the server. */
internal interface ServerServices {
    val config: ServerConfig

    /** Maps [path] (or not, for an empty file) as a fresh generation. */
    fun mapGeneration(path: Path, size: Long): Generation

    /** Builds the provider through [ServerConfig.providerFactory]. */
    fun buildProvider(session: DocumentSession, source: LargeBytes): BinaryProvider

    /** Sends `hexana/documentChanged`. */
    fun documentChanged(docId: String, reason: String)

    /** The `hexana/structure` result of [session]: forces the parse; throws when it fails. */
    suspend fun computeStructure(session: DocumentSession): JsonObject
}
