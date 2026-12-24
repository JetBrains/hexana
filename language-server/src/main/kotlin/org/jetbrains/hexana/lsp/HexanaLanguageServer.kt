package org.jetbrains.hexana.lsp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.io.indexOf
import org.jetbrains.hexana.lsp.jsonrpc.JsonRpcEndpoint
import org.jetbrains.hexana.lsp.jsonrpc.LspFrameReader
import org.jetbrains.hexana.lsp.jsonrpc.RpcCodes
import org.jetbrains.hexana.lsp.jsonrpc.RpcException
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderKind
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.providers.resolveBinaryProviderKind
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsProvider
import org.jetbrains.hexana.shared.fileTypeDescription
import org.jetbrains.hexana.shared.remote.RemoteTabIds
import org.jetbrains.hexana.shared.remote.TabOrderKey
import org.jetbrains.hexana.shared.remote.TableWire
import org.jetbrains.hexana.shared.remote.orderTableTabs
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The Hexana language server: LSP base protocol and lifecycle plus the `hexana/` requests, over one
 * stdio-like connection.
 */
class HexanaLanguageServer(val config: ServerConfig = ServerConfig()) {
    private val mappings = AtomicInteger()
    private val documents = ConcurrentHashMap<String, DocumentSession>()
    private val nextDocId = AtomicInteger(1)

    @Volatile
    private var state = State.Uninitialized

    private enum class State { Uninitialized, Running, ShutdownRequested }

    private val services = object : ServerServices {
        override val config: ServerConfig get() = this@HexanaLanguageServer.config

        override fun mapGeneration(path: Path, size: Long): Generation = mapFile(path, size)

        override fun buildProvider(session: DocumentSession, source: LargeBytes): BinaryProvider =
            config.providerFactory.create(session.kind, DocumentSession.head(source), session.path.toString(), source.size, source)

        override suspend fun computeStructure(session: DocumentSession): JsonObject = structureOf(session)

        override fun documentChanged(docId: String, reason: String) {
            endpoint?.notify(
                "hexana/documentChanged",
                buildJsonObject {
                    put("docId", docId)
                    put("reason", reason)
                },
            )
        }
    }

    @Volatile
    private var endpoint: JsonRpcEndpoint? = null

    /** Parent of every document scope; cancelled when [run] returns. */
    @Volatile
    private var rootJob: Job = SupervisorJob()

    /**
     * Serves [input]/[output] until `exit`, end of [input], or the `initialize` `processId` dying.
     * Closes every mapping before it returns.
     *
     * @return the process exit code: 0 after `shutdown` + `exit`, 1 otherwise
     */
    fun run(input: InputStream, output: OutputStream): Int {
        val serverJob = SupervisorJob()
        rootJob = serverJob
        val scope = CoroutineScope(serverJob + Dispatchers.Default)
        val rpc = JsonRpcEndpoint(output, scope)
        rpc.onUnexpectedFailure = { method, error -> log("$method failed: ${error.stackTraceToString()}") }
        endpoint = rpc
        val exitCode = CompletableFuture<Int>()
        val connection = Connection(rpc, scope, exitCode)
        thread(name = "hexana-lsp-reader", isDaemon = true) {
            val reader = LspFrameReader(input)
            try {
                while (!exitCode.isDone) {
                    val body = reader.read() ?: break
                    connection.handle(body)
                }
            } catch (e: Exception) {
                log("input closed: ${e.message}")
            } catch (e: Error) {
                // Logged before the exit code is set: the process may exit right after that.
                log("reader failed: ${e.stackTraceToString()}")
            } finally {
                exitCode.complete(1)
            }
        }
        val code = try {
            exitCode.get()
        } finally {
            documents.values.toList().forEach { it.close(except = null) }
            documents.clear()
            scope.cancel()
        }
        return code
    }

    /** Number of file mappings currently open, across all documents. */
    fun openMappingCount(): Int = mappings.get()

    private fun mapFile(path: Path, size: Long): Generation {
        if (size == 0L) return Generation(DocumentSession.EMPTY_SOURCE, null)
        val mapping = SegmentFileBytes.map(
            path,
            size,
            onOpen = { mappings.incrementAndGet() },
            onClose = {
                config.onMappingReleased()
                mappings.decrementAndGet()
            },
        )
        return Generation(mapping, mapping)
    }

    private inner class Connection(
        private val rpc: JsonRpcEndpoint,
        private val scope: CoroutineScope,
        private val exitCode: CompletableFuture<Int>,
    ) {
        fun handle(body: String) {
            val message = try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (_: Exception) {
                null
            }
            if (message == null) {
                rpc.replyError(JsonRpcEndpoint.NO_ID, RpcCodes.PARSE_ERROR, "Parse error")
                return
            }
            val method = (message["method"] as? JsonPrimitive)?.content
            val id = message["id"]?.takeUnless { it is JsonNull }
            val params = message["params"]
            when {
                method == null -> Unit // A reply to a server request; the server sends none.
                id == null -> notification(method, params)
                else -> request(id, method, params)
            }
        }

        private fun notification(method: String, params: JsonElement?) {
            when (method) {
                "exit" -> exitCode.complete(if (state == State.ShutdownRequested) 0 else 1)
                "\$/cancelRequest" -> ((params as? JsonObject)?.get("id") as? JsonPrimitive)?.let(rpc::cancel)
                // Releasing a mapping can wait for readers of its arena, so it never runs on the reader thread.
                "workspace/didChangeWatchedFiles" ->
                    if (state == State.Running) scope.launch(Dispatchers.IO) { watchedFilesChanged(params) }
                // `initialized`, `$/setTrace` and any unknown notification: no reply, nothing to do.
                else -> Unit
            }
        }

        private fun request(id: JsonElement, method: String, params: JsonElement?) {
            // Lifecycle requests are answered in order on the reader thread.
            when (method) {
                "initialize" -> return initialize(id, params)
                "shutdown" -> {
                    if (state == State.Uninitialized) return notInitialized(id)
                    state = State.ShutdownRequested
                    return rpc.reply(id, JsonNull)
                }
            }
            when (state) {
                State.Uninitialized -> return notInitialized(id)
                State.ShutdownRequested -> return rpc.replyError(id, RpcCodes.INVALID_REQUEST, "The server is shutting down")
                State.Running -> Unit
            }
            val handler: (suspend (JsonObject) -> JsonElement)? = when (method) {
                "hexana/open" -> ::open
                "hexana/close" -> ::close
                "hexana/readRange" -> ::readRange
                "hexana/search" -> ::search
                "hexana/structure" -> ::structure
                "hexana/tabs" -> ::tabs
                "hexana/tab" -> ::tab
                "hexana/tableRows" -> ::tableRows
                else -> null
            }
            if (handler == null) return rpc.replyError(id, RpcCodes.METHOD_NOT_FOUND, "Unknown method: $method")
            val paramsObject = params as? JsonObject ?: return rpc.replyError(id, RpcCodes.INVALID_PARAMS, "Params must be an object")
            rpc.launchRequest(id, method) { handler(paramsObject) }
        }

        private fun notInitialized(id: JsonElement) = rpc.replyError(id, RpcCodes.SERVER_NOT_INITIALIZED, "Server not initialized")

        private fun initialize(id: JsonElement, params: JsonElement?) {
            if (state != State.Uninitialized) return rpc.replyError(id, RpcCodes.INVALID_REQUEST, "Already initialized")
            val paramsObject = params as? JsonObject
            val options = paramsObject?.get("initializationOptions") as? JsonObject
            val version = (options?.get("protocolVersion") as? JsonPrimitive)?.content?.toIntOrNull()
            if (version != PROTOCOL_VERSION) {
                val message = "Unsupported protocol version $version; this server speaks $PROTOCOL_VERSION"
                return rpc.replyError(id, RpcCodes.INVALID_PARAMS, message)
            }
            val processId = (paramsObject["processId"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toLongOrNull()
            state = State.Running
            rpc.reply(id, initializeResult())
            if (processId != null) watchParent(processId)
        }

        /** Owner process gone: stop, so an orphaned server never keeps a mapping. */
        private fun watchParent(pid: Long) {
            scope.launch {
                while (isActive) {
                    delay(config.parentPollMillis)
                    if (!config.isProcessAlive(pid)) {
                        log("parent process $pid is gone, exiting")
                        exitCode.complete(1)
                        return@launch
                    }
                }
            }
        }

        private fun watchedFilesChanged(params: JsonElement?) {
            val changes = (params as? JsonObject)?.get("changes") as? JsonArray ?: return
            for (change in changes) {
                val obj = change as? JsonObject ?: continue
                val uri = (obj["uri"] as? JsonPrimitive)?.content ?: continue
                val type = (obj["type"] as? JsonPrimitive)?.content?.toIntOrNull() ?: continue
                val path = runCatching { Path.of(URI(uri)).toAbsolutePath().normalize() }.getOrNull() ?: continue
                for (session in documents.values) {
                    if (session.path == path) session.onWatchedChange(deleted = type == WATCHED_DELETED)
                }
            }
        }
    }

    private fun initializeResult(): JsonObject = buildJsonObject {
        put("serverInfo", buildJsonObject {
            put("name", SERVER_NAME)
            put("version", serverVersion())
        })
        put("capabilities", buildJsonObject {
            put("experimental", buildJsonObject {
                put("hexana", buildJsonObject {
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("maxReadBytes", MAX_READ_BYTES)
                    put("maxRowsPerPage", MAX_ROWS_PER_PAGE)
                    put("maxSearchPatternBytes", MAX_SEARCH_PATTERN_BYTES)
                })
            })
        })
    }

    // ---- hexana/open and hexana/close -------------------------------------------------------------

    private suspend fun open(params: JsonObject): JsonElement {
        var registered: DocumentSession? = null
        try {
            return openDocument(params) { registered = it }
        } catch (t: Throwable) {
            // withContext can throw a cancellation after the document was registered. The client never gets
            // the id, so nobody else would close it.
            registered?.let {
                documents.remove(it.docId)
                it.close(except = null)
            }
            throw t
        }
    }

    /** Maps and registers the document; [onRegistered] gets it as soon as it is in [documents]. */
    private suspend fun openDocument(
        params: JsonObject,
        onRegistered: (DocumentSession) -> Unit,
    ): JsonElement = withContext(Dispatchers.IO) {
        if (config.testHooks.delayOpenMs > 0) delay(config.testHooks.delayOpenMs)
        val path = Path.of(params.string("path")).toAbsolutePath().normalize()
        val stamp = try {
            FileStamp.of(path)
        } catch (_: NoSuchFileException) {
            throw RequestFailed(DocumentSession.KIND_FILE_GONE, "No such file: $path")
        } catch (e: java.io.IOException) {
            throw openFailure(e)
        }
        val generation = try {
            mapFile(path, stamp.size)
        } catch (e: java.io.IOException) {
            throw openFailure(e)
        }
        try {
            val fileName = path.fileName?.toString() ?: path.toString()
            val head = DocumentSession.head(generation.source)
            // Format detection only: the provider (which parses, for Wasm) is built by the first tab request.
            val kind = resolveBinaryProviderKind(head, fileName)
            val label = formatLabel(kind, generation, path, fileName)
            val docId = "d${nextDocId.getAndIncrement()}"
            val session = DocumentSession(docId, path, fileName, kind, stamp, generation, services, rootJob)
            documents[docId] = session
            onRegistered(session)
            buildJsonObject {
                put("docId", docId)
                put("fileName", fileName)
                put("fileSize", stamp.size)
                put("format", buildJsonObject {
                    put("label", label)
                    // The fixed, structure-backed Sections tab: the built-in viewer's rule, decided from the kind alone.
                    put("structureTab", kind == BinaryProviderKind.Wasm || kind == BinaryProviderKind.WasmComponent)
                })
            }
        } catch (t: Throwable) {
            generation.mapping?.close()
            throw t
        }
    }

    /**
     * The failure of an `open` that hit [e]. The message is shown to the user, so it names the reason in plain
     * words: a file-system exception's own message is often just the path.
     */
    private fun openFailure(e: java.io.IOException): RequestFailed = when {
        e is AccessDeniedException -> RequestFailed(KIND_IO_ERROR, "Permission denied")
        e is NoSuchFileException -> RequestFailed(DocumentSession.KIND_FILE_GONE, "The file no longer exists")
        e is FileSystemException && !e.reason.isNullOrBlank() -> RequestFailed(KIND_IO_ERROR, e.reason!!)
        e is FileSystemException -> RequestFailed(KIND_IO_ERROR, "The file could not be read")
        else -> RequestFailed(KIND_IO_ERROR, e.message ?: "The file could not be read")
    }

    /**
     * The format badge label without parsing. The Wasm, component, Parquet and Arrow labels are the ones
     * [fileTypeDescription] gives. Every other kind is cheap to construct, so open builds its provider through
     * [ServerConfig.providerFactory], takes the label from that function and keeps the provider as the
     * generation's own: a session still builds one provider.
     */
    private fun formatLabel(kind: BinaryProviderKind, generation: Generation, path: Path, fileName: String): String = when (kind) {
        BinaryProviderKind.Wasm -> "Core Wasm"
        BinaryProviderKind.WasmComponent -> "Component Model"
        BinaryProviderKind.Parquet -> "Apache Parquet"
        is BinaryProviderKind.Arrow -> "Apache Arrow IPC"
        else -> runCatching {
            val source = generation.source
            val provider = config.providerFactory.create(kind, DocumentSession.head(source), path.toString(), source.size, source)
            generation.provider = CompletableDeferred(provider)
            fileTypeDescription(provider, fileName)
        }.getOrDefault("Binary")
    }

    private suspend fun close(params: JsonObject): JsonElement {
        val docId = params.string("docId")
        val session = documents.remove(docId) ?: throw DocumentSession.documentNotFound()
        session.close(except = currentCoroutineContext().job)
        return JsonNull
    }

    private fun session(params: JsonObject): DocumentSession =
        documents[params.string("docId")] ?: throw DocumentSession.documentNotFound()

    // ---- bytes --------------------------------------------------------------------------------------

    private suspend fun readRange(params: JsonObject): JsonElement {
        val session = session(params)
        val offset = params.long("offset")
        val length = params.long("length")
        if (length <= 0) throw RpcException(RpcCodes.INVALID_PARAMS, "length must be positive")
        if (length > MAX_READ_BYTES) throw RequestFailed(KIND_TOO_LARGE, "At most $MAX_READ_BYTES bytes per read")
        return session.request {
            if (offset < 0 || offset >= session.fileSize) {
                throw RequestFailed(KIND_OUT_OF_RANGE, "Offset $offset is outside the file of ${session.fileSize} bytes")
            }
            val count = minOf(length, session.fileSize - offset).toInt()
            val data = withContext(Dispatchers.IO) {
                session.withBytes { bytes -> ByteArray(count).also { bytes.read(offset, it, 0, count) } }
            }
            buildJsonObject {
                put("offset", offset)
                put("data", Base64.getEncoder().encodeToString(data))
            }
        }
    }

    private suspend fun search(params: JsonObject): JsonElement {
        val session = session(params)
        val pattern = try {
            Base64.getDecoder().decode(params.string("pattern"))
        } catch (e: IllegalArgumentException) {
            throw RpcException(RpcCodes.INVALID_PARAMS, "pattern is not base64: ${e.message}")
        }
        if (pattern.size > MAX_SEARCH_PATTERN_BYTES) throw RequestFailed(KIND_TOO_LARGE, "At most $MAX_SEARCH_PATTERN_BYTES pattern bytes")
        val from = params.long("from")
        val reverse = params["reverse"]?.jsonPrimitive?.boolean ?: false
        return session.request {
            val offset = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                session.withBytes { bytes -> bytes.indexOf(pattern, from, reverse) { job.ensureActive() } }
            }
            buildJsonObject { put("offset", offset) }
        }
    }

    // ---- structure ------------------------------------------------------------------------------------

    /** `hexana/structure`: the session's parse gate. A parse that throws answers `parseFailed`. */
    private suspend fun structure(params: JsonObject): JsonElement {
        val session = session(params)
        return session.request {
            try {
                session.structure()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                throw e
            } catch (e: InternalError) {
                throw e
            } catch (e: Throwable) {
                throw session.deadFailure() ?: RequestFailed(KIND_PARSE_FAILED, e.message ?: e.toString())
            }
        }
    }

    /** The gate's computation: forces the provider's parse, then reads coverage and structure ranges. */
    private suspend fun structureOf(session: DocumentSession): JsonObject {
        if (config.testHooks.failStructure) error(TestHooks.FAILURE_MESSAGE)
        val provider = session.provider()
        return withContext(session.tabDispatcher) {
            val ranges = provider.structureRanges
            val coverage = provider.parseCoverage(session.fileSize)
            buildJsonObject {
                put("coverage", buildJsonObject {
                    when (coverage) {
                        ParseCoverage.WholeFile -> put("kind", "whole")
                        is ParseCoverage.Prefix -> {
                            put("kind", "prefix")
                            put("parsedBytes", coverage.parsedBytes)
                            put("missing", coverage.missing)
                        }
                    }
                })
                put("structureRanges", buildJsonArray {
                    for (range in ranges.asSequence().take(MAX_STRUCTURE_RANGES)) {
                        add(buildJsonObject {
                            put("offset", range.offset)
                            put("size", range.size)
                            put("label", range.label)
                            range.tabName?.let { put("tabName", it) }
                        })
                    }
                })
                put("structureRangesTruncated", ranges.size > MAX_STRUCTURE_RANGES)
            }
        }
    }

    /**
     * Runs a tab-side computation ([block]) and maps its failure: a stale or closed document keeps its own
     * error; otherwise, if the parse gate failed, `parseFailed` with the gate's message (one parse error for
     * every tab); else `tabFailed` with this computation's message.
     */
    private suspend fun <T> tabSide(session: DocumentSession, block: suspend () -> T): T {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            throw e
        } catch (e: InternalError) {
            throw e
        } catch (e: Throwable) {
            session.deadFailure()?.let { throw it }
            val parse = session.gateFailure()
            throw when (parse) {
                null -> RequestFailed(KIND_TAB_FAILED, e.message ?: e.toString())
                is RpcException -> parse
                else -> RequestFailed(KIND_PARSE_FAILED, parse.message ?: parse.toString())
            }
        }
    }

    // ---- tabs -----------------------------------------------------------------------------------------

    private class Placeholder(
        val id: String,
        val title: String,
        val kind: String,
        val priority: TabPriority,
        val providerIndex: Int,
        val indexInProvider: Int,
    )

    private suspend fun tabs(params: JsonObject): JsonElement {
        val session = session(params)
        return session.request {
            val placeholders = tabSide(session) {
                val provider = session.provider()
                withContext(session.tabDispatcher) {
                    buildList {
                        for ((providerIndex, tabsProvider) in config.tabProviders.withIndex()) {
                            currentCoroutineContext().ensureActive()
                            addAll(placeholdersOf(providerIndex, tabsProvider, provider, session))
                        }
                    }
                }
            }
            val ordered = orderTableTabs(placeholders) { TabOrderKey(it.priority, it.providerIndex, it.indexInProvider) }
            buildJsonObject {
                put("placeholders", buildJsonArray {
                    for (p in ordered.normal + ordered.low) {
                        add(buildJsonObject {
                            put("id", p.id)
                            put("title", p.title)
                            put("kind", p.kind)
                            put("priority", p.priority.name)
                            put("providerIndex", p.providerIndex)
                            put("indexInProvider", p.indexInProvider)
                        })
                    }
                })
            }
        }
    }

    private fun placeholdersOf(
        providerIndex: Int,
        tabsProvider: TableTabsProvider,
        provider: BinaryProvider,
        session: DocumentSession,
    ): List<Placeholder> {
        val names = tabsProvider.availableTabNames(provider, session.tabsContext)
            ?: return listOf(Placeholder(RemoteTabIds.provider(providerIndex), "", KIND_PROVIDER, TabPriority.High, providerIndex, 0))
        val (ordinary, grouped) = names
        val remainder = Placeholder(RemoteTabIds.remainder(providerIndex), "", KIND_REMAINDER, TabPriority.High, providerIndex, -1)
        return listOf(remainder) + ordinary.mapIndexed { i, name ->
            Placeholder(
                RemoteTabIds.tab(providerIndex, name), name, KIND_TABLE, tabsProvider.tabPriority(name, provider), providerIndex, i,
            )
        } + grouped.mapIndexed { g, name ->
            Placeholder(
                RemoteTabIds.tab(providerIndex, name),
                name,
                KIND_GROUP,
                tabsProvider.tabPriority(name, provider),
                providerIndex,
                ordinary.size + g,
            )
        }
    }

    private suspend fun tab(params: JsonObject): JsonElement {
        val session = session(params)
        val placeholderId = params.string("placeholderId")
        return session.request {
            val tabs = resolvePlaceholder(session, placeholderId)
            currentCoroutineContext().ensureActive()
            buildJsonObject { put("tabs", JsonArray(tabs)) }
        }
    }

    /** The `TabInfo`s placeholder [placeholderId] resolves to; memoized per document, failures are not. */
    private suspend fun resolvePlaceholder(session: DocumentSession, placeholderId: String): List<JsonObject> {
        val providerIndex = placeholderId.substringBefore(':').toIntOrNull()
        val name = placeholderId.substringAfter(':', "")
        if (providerIndex == null || providerIndex !in config.tabProviders.indices || name.isEmpty()) {
            throw RequestFailed(KIND_TAB_NOT_FOUND, "No placeholder $placeholderId")
        }
        val tabsProvider = config.tabProviders[providerIndex]
        return session.resolveTab(placeholderId) { generation ->
            tabSide(session) {
                val provider = session.provider()
                val names = tabsProvider.availableTabNames(provider, session.tabsContext)
                when {
                    name == "*" -> resolveWholeProvider(session, generation, providerIndex, tabsProvider, provider)
                    name == "+" -> {
                        if (names == null) throw RequestFailed(KIND_TAB_NOT_FOUND, "No placeholder $placeholderId")
                        resolveRemainder(session, generation, providerIndex, tabsProvider, provider, names)
                    }
                    names != null && name in names.second ->
                        resolveGroup(session, generation, providerIndex, name, names.first.size + names.second.indexOf(name))
                    else -> {
                        val index = names?.first?.indexOf(name)?.coerceAtLeast(0) ?: 0
                        resolveTable(session, generation, providerIndex, tabsProvider, provider, name, index)
                    }
                }
            }
        }
    }

    /** `delayTab` / `failTab`: hooks of a named placeholder. */
    private fun namedPlaceholderHooks(name: String) {
        if (!config.testHooks.isActive) return
        config.testHooks.delayTabMs[name]?.let { Thread.sleep(it) }
        if (name in config.testHooks.failTab) error(TestHooks.FAILURE_MESSAGE)
    }

    private fun resolveTable(
        session: DocumentSession,
        generation: Generation,
        providerIndex: Int,
        tabsProvider: TableTabsProvider,
        provider: BinaryProvider,
        name: String,
        indexInProvider: Int,
    ): List<JsonObject> {
        namedPlaceholderHooks(name)
        val descriptor = tabsProvider.singleTab(name, provider, session.tabsContext) ?: return emptyList()
        val id = RemoteTabIds.tab(providerIndex, name)
        session.registerTable(generation, id, descriptor)
        return listOf(TableWire.encodeTabInfo(descriptor, id, providerIndex, indexInProvider))
    }

    private suspend fun resolveGroup(
        session: DocumentSession,
        generation: Generation,
        providerIndex: Int,
        name: String,
        indexInProvider: Int,
    ): List<JsonObject> {
        namedPlaceholderHooks(name)
        val group = session.groupedTabs(providerIndex).firstOrNull { it.name == name } ?: return emptyList()
        val id = RemoteTabIds.tab(providerIndex, name)
        val info = TableWire.encodeGroupInfo(group, id, providerIndex, indexInProvider) ?: return emptyList()
        group.innerTabs.forEach { session.registerTable(generation, RemoteTabIds.inner(id, it.name), it) }
        if (group.innerTabs.size == 1) generation.tables[id] = group.innerTabs.single()
        return listOf(info)
    }

    private suspend fun resolveWholeProvider(
        session: DocumentSession,
        generation: Generation,
        providerIndex: Int,
        tabsProvider: TableTabsProvider,
        provider: BinaryProvider,
    ): List<JsonObject> {
        // `delayProviderTabs` / `failProviderTabs`: hooks of every provider placeholder.
        if (config.testHooks.delayProviderTabsMs > 0) delay(config.testHooks.delayProviderTabsMs)
        if (config.testHooks.failProviderTabs) error(TestHooks.FAILURE_MESSAGE)
        val ordinary = tabsProvider.tableTabs(provider, session.tabsContext)
        val result = ArrayList<JsonObject>()
        ordinary.forEachIndexed { i, descriptor ->
            val id = RemoteTabIds.tab(providerIndex, descriptor.name)
            session.registerTable(generation, id, descriptor)
            result += TableWire.encodeTabInfo(descriptor, id, providerIndex, i)
        }
        session.groupedTabs(providerIndex).forEachIndexed { g, group ->
            val id = RemoteTabIds.tab(providerIndex, group.name)
            val info = TableWire.encodeGroupInfo(group, id, providerIndex, ordinary.size + g) ?: return@forEachIndexed
            group.innerTabs.forEach { session.registerTable(generation, RemoteTabIds.inner(id, it.name), it) }
            if (group.innerTabs.size == 1) generation.tables[id] = group.innerTabs.single()
            result += info
        }
        return result
    }

    /**
     * The `remainder` placeholder: the `tableTabs` and `groupedTabs` entries the probe [names] did not advertise.
     * Each keeps the place the in-process order gives it. The ordinary and the grouped lists form one index space,
     * as the named placeholders do (a grouped probe name at `g` has index `ordinary.size + g`): a remainder entry
     * takes the index of the nearest advertised name before it in `tableTabs` followed by `groupedTabs` (`-1` when
     * there is none) and a `subIndex` counting from 1 after that name.
     */
    private suspend fun resolveRemainder(
        session: DocumentSession,
        generation: Generation,
        providerIndex: Int,
        tabsProvider: TableTabsProvider,
        provider: BinaryProvider,
        names: Pair<List<String>, List<String>>,
    ): List<JsonObject> {
        val (ordinary, grouped) = names
        val advertised = HashMap<String, Int>()
        ordinary.forEachIndexed { i, name -> advertised.putIfAbsent(name, i) }
        grouped.forEachIndexed { g, name -> advertised.putIfAbsent(name, ordinary.size + g) }
        var anchor = -1
        var subIndex = 0
        /** The order key of the next entry named [name], or `null` when the probe advertised it. */
        fun place(name: String): Pair<Int, Int>? {
            advertised[name]?.let {
                anchor = it
                subIndex = 0
                return null
            }
            return anchor to ++subIndex
        }

        val result = ArrayList<JsonObject>()
        for (descriptor in tabsProvider.tableTabs(provider, session.tabsContext)) {
            val (index, sub) = place(descriptor.name) ?: continue
            val id = RemoteTabIds.tab(providerIndex, descriptor.name)
            session.registerTable(generation, id, descriptor)
            result += TableWire.encodeTabInfo(descriptor, id, providerIndex, index, sub)
        }
        for (group in session.groupedTabs(providerIndex)) {
            val (index, sub) = place(group.name) ?: continue
            val id = RemoteTabIds.tab(providerIndex, group.name)
            val info = TableWire.encodeGroupInfo(group, id, providerIndex, index, sub) ?: continue
            group.innerTabs.forEach { session.registerTable(generation, RemoteTabIds.inner(id, it.name), it) }
            if (group.innerTabs.size == 1) generation.tables[id] = group.innerTabs.single()
            result += info
        }
        return result
    }

    private suspend fun tableRows(params: JsonObject): JsonElement {
        val session = session(params)
        val tabId = params.string("tabId")
        val from = params.int("from")
        val count = params.int("count")
        if (from < 0 || count < 0) throw RpcException(RpcCodes.INVALID_PARAMS, "from and count must not be negative")
        if (count > MAX_ROWS_PER_PAGE) throw RequestFailed(KIND_TOO_LARGE, "At most $MAX_ROWS_PER_PAGE rows per page")
        return session.request {
            val descriptor = tableFor(session, tabId)
            withContext(session.tabDispatcher) {
                tabSide(session) {
                    // `failTableRows` matches the resolved title, so it reaches the tabs of provider placeholders too.
                    if (descriptor.name in config.testHooks.failTableRows) error("Test hook failTableRows=${descriptor.name}")
                    val rows = TableWire.encodeRows(descriptor, from, count)
                    currentCoroutineContext().ensureActive()
                    buildJsonObject {
                        put("tabId", tabId)
                        put("rowCount", descriptor.rowCount)
                        put("rows", rows)
                    }
                }
            }
        }
    }

    /**
     * The table behind [tabId]. Resolves its placeholder first when needed: the tab itself, a group
     * whose inner tab it is, or the provider placeholder of its provider.
     */
    private suspend fun tableFor(session: DocumentSession, tabId: String): TableTabDescriptor {
        session.currentGeneration().tables[tabId]?.let { return it }
        val candidates = buildList {
            add(tabId)
            var cut = tabId.lastIndexOf('/')
            while (cut > 0) {
                add(tabId.substring(0, cut))
                cut = tabId.lastIndexOf('/', cut - 1)
            }
            tabId.substringBefore(':').toIntOrNull()?.let { add(RemoteTabIds.provider(it)) }
        }
        for (placeholderId in candidates) {
            try {
                resolvePlaceholder(session, placeholderId)
            } catch (e: RequestFailed) {
                if (e.kind != KIND_TAB_NOT_FOUND) throw e
            }
            session.currentGeneration().tables[tabId]?.let { return it }
        }
        throw RequestFailed(KIND_TAB_NOT_FOUND, "No tab $tabId")
    }

    private fun JsonObject.string(key: String): String =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
            ?: throw RpcException(RpcCodes.INVALID_PARAMS, "Missing parameter $key")

    private fun JsonObject.long(key: String): Long {
        val value = this[key] as? JsonPrimitive ?: throw RpcException(RpcCodes.INVALID_PARAMS, "Missing parameter $key")
        return value.content.toLongOrNull() ?: value.content.toDoubleOrNull()?.toLong()
            ?: throw RpcException(RpcCodes.INVALID_PARAMS, "Parameter $key is not a number")
    }

    private fun JsonObject.int(key: String): Int = long(key).toInt()

    companion object {
        const val SERVER_NAME: String = "hexana-language-server"
        const val PROTOCOL_VERSION: Int = 2
        const val MAX_READ_BYTES: Int = 1_048_576
        const val MAX_ROWS_PER_PAGE: Int = 5_000
        const val MAX_SEARCH_PATTERN_BYTES: Int = 65_536
        const val MAX_STRUCTURE_RANGES: Int = 100_000

        private const val WATCHED_DELETED = 3
        private const val KIND_TABLE = "table"
        private const val KIND_GROUP = "group"
        private const val KIND_PROVIDER = "provider"
        private const val KIND_REMAINDER = "remainder"
        private const val KIND_IO_ERROR = "ioError"
        private const val KIND_OUT_OF_RANGE = "outOfRange"
        private const val KIND_TOO_LARGE = "tooLarge"
        private const val KIND_TAB_NOT_FOUND = "tabNotFound"
        private const val KIND_TAB_FAILED = "tabFailed"
        private const val KIND_PARSE_FAILED = "parseFailed"

        /** The version the launcher passes as `-Dhexana.version`, or `dev`. */
        fun serverVersion(): String = System.getProperty("hexana.version") ?: "dev"

        /** Diagnostics go to stderr; stdout carries protocol frames only. */
        fun log(message: String) {
            System.err.println("[hexana-language-server] $message")
        }
    }
}
