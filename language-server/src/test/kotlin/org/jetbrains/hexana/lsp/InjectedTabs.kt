package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderKind
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [TableTabsProvider] whose tabs are scripted by the test: per-tab sleeps and failures, and call counters.
 * Every name in [names] is an ordinary tab, every name in [groups] a grouped tab with two inner tabs.
 */
class InjectedTabsProvider(
    private val names: List<String>,
    private val groups: List<String> = emptyList(),
    private val rowCount: Int = 5,
) : TableTabsProvider {
    /** Sleep before `singleTab(name)` returns, in milliseconds. */
    val delays = ConcurrentHashMap<String, Long>()

    /** Exception message `singleTab(name)` throws; remove the entry to clear the fault. */
    val failures = ConcurrentHashMap<String, String>()

    /** Sleep before `groupedTabs` returns, in milliseconds. */
    @Volatile
    var groupedDelayMs: Long = 0

    /** How many times `groupedTabs` ran. */
    val groupedTabsCalls = AtomicInteger()

    private val calls = ConcurrentHashMap<String, AtomicInteger>()

    /** How many times `singleTab(name)` ran, cancelled or not. */
    fun singleTabCalls(name: String): Int = calls[name]?.get() ?: 0

    override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = emptyList()

    override fun groupedTabs(provider: BinaryProvider): List<GroupedTableTabDescriptor> {
        groupedTabsCalls.incrementAndGet()
        if (groupedDelayMs > 0) Thread.sleep(groupedDelayMs)
        return groups.map { GroupedTableTabDescriptor(it, listOf(descriptor("$it one"), descriptor("$it two"))) }
    }

    override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>> =
        names to groups

    override fun singleTab(name: String, provider: BinaryProvider, context: TableTabsContext): TableTabDescriptor? {
        if (name !in names) return null
        calls.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
        delays[name]?.let { Thread.sleep(it) }
        failures[name]?.let { throw IllegalStateException(it) }
        return descriptor(name)
    }

    private fun descriptor(name: String) = TableTabDescriptor(
        name = name,
        columns = listOf(
            ColumnDescriptor("Value") { CellValue(it) },
            ColumnDescriptor("Label") { CellValue("$name-$it") },
        ),
        rowCount = rowCount,
    )
}

/** A [ProviderFactory] that counts its calls and builds the provider the default way. */
class CountingProviderFactory : ProviderFactory {
    val count = AtomicInteger()

    override fun create(
        kind: BinaryProviderKind,
        head: CommonByteBuffer,
        path: String,
        fileSize: Long,
        source: LargeBytes,
    ): BinaryProvider {
        count.incrementAndGet()
        return ProviderFactory.DEFAULT.create(kind, head, path, fileSize, source)
    }
}

/** A temporary directory removed on [close]. */
class LspTempDir : AutoCloseable {
    val path: Path = Files.createTempDirectory("hexana-lsp-test")

    /** A file of [size] bytes, byte `i` being `i % 251`, so reads are easy to check. */
    fun patternFile(name: String = "sample.bin", size: Int = 4096): Path =
        path.resolve(name).also { Files.write(it, LspTestSupport.patternBytes(size)) }

    /** A core Wasm module with only the 8 byte header: `\0asm`, version 1. */
    fun minimalWasm(name: String = "empty.wasm"): Path =
        path.resolve(name).also { Files.write(it, byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)) }

    override fun close() {
        path.toFile().deleteRecursively()
    }
}

/** Helpers shared by the lifecycle and concurrency tests; import the members you need. */
object LspTestSupport {
    fun patternBytes(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

    /** `hexana/open` and its `docId`. */
    fun LspTestClient.openDoc(path: Path): String = open(path.toString()).string("docId")

    /** The placeholder ids `hexana/tabs` returns, in order. */
    fun LspTestClient.placeholderIds(docId: String): List<String> =
        docRequest("hexana/tabs", docId).okObject()["placeholders"]!!.jsonArray.map { it.jsonObject.string("id") }

    /**
     * The placeholder ids without the hidden remainder placeholders (`"<i>:+"`, one per provider with a name probe),
     * in order. Tests that pin the visible placeholder list use this.
     */
    fun LspTestClient.namedPlaceholderIds(docId: String): List<String> = placeholderIds(docId).filterNot { it.endsWith(":+") }

    /** `hexana/tab` for [placeholderId]. */
    fun LspTestClient.tab(docId: String, placeholderId: String, timeoutMs: Long = 10_000): RpcReply =
        docRequest("hexana/tab", docId, timeoutMs) { put("placeholderId", placeholderId) }

    /** `hexana/tableRows` of [tabId]. */
    fun LspTestClient.tableRows(docId: String, tabId: String, from: Int = 0, count: Int = 100): RpcReply =
        docRequest("hexana/tableRows", docId) {
            put("tabId", tabId)
            put("from", from)
            put("count", count)
        }

    /** `hexana/readRange`. */
    fun LspTestClient.readRange(docId: String, offset: Long, length: Int, timeoutMs: Long = 10_000): RpcReply =
        docRequest("hexana/readRange", docId, timeoutMs) {
            put("offset", offset)
            put("length", length)
        }

    fun readRangeBytes(reply: RpcReply): ByteArray = Base64.getDecoder().decode(reply.okObject().string("data"))

    /** Runs [block] and returns its value with the elapsed milliseconds. */
    fun <T> timed(block: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val value = block()
        return value to (System.nanoTime() - start) / 1_000_000
    }

    /** Polls [condition] every 20 ms until it holds; fails after [timeoutMs]. */
    fun awaitCondition(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("$what did not hold within $timeoutMs ms")
            Thread.sleep(20)
        }
    }

    /** The real server as a child process: [jvmArgs], the test classpath, `MainKt --stdio`; its stderr goes to [stderr]. */
    fun spawnServer(vararg jvmArgs: String, stderr: ProcessBuilder.Redirect = ProcessBuilder.Redirect.INHERIT): Process {
        val java = ProcessHandle.current().info().command().orElseThrow { IllegalStateException("no java command") }
        val command = listOf(java, *jvmArgs, "-cp", System.getProperty("java.class.path"), "org.jetbrains.hexana.lsp.MainKt", "--stdio")
        return ProcessBuilder(command)
            .redirectError(stderr)
            .start()
    }

    /** A framed `initialize` request with id 1. */
    fun initializeFrame(): ByteArray = LspTestClient.frame(
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":null,"rootUri":null,"capabilities":{},""" +
            """"initializationOptions":{"protocolVersion":2,"clientVersion":"test"}}}""",
    )
}
