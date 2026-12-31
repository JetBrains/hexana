package org.jetbrains.hexana.run

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutputType
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A scripted LLDB process behind a real [LldbCommunicator]. Records every line the communicator writes, in order, and
 * hands it to [onQuestion] or [onCommand] on the one thread that also delivers the output, like LLDB, which reads one
 * command after the other.
 *
 * A new instance answers nothing except the question for Python and the end markers of `sendCommandAndCollectOutput`.
 * With [hasPython] `false`, every `script` command fails, as in the LLDB of the wasi-sdk.
 */
internal class ScriptedLldb(private val hasPython: Boolean = true) : AutoCloseable {
    /** One `lldb.hexana_ask` line, with its argument decoded. */
    data class Question(val id: String, val kind: String, val argument: String, val line: String)

    data class Written(val line: String, val atNanos: Long)

    val written = CopyOnWriteArrayList<Written>()
    val questions = CopyOnWriteArrayList<Question>()

    @Volatile
    var onQuestion: (Question) -> Unit = {}

    @Volatile
    var onCommand: (String) -> Unit = {}

    /** Runs on the thread that wrote the command, before it can write the next one. */
    @Volatile
    var whenWritten: (String) -> Unit = {}

    @Volatile
    var answersEndMarkers = true

    private val outputThread = Executors.newSingleThreadExecutor { Thread(it, OUTPUT_THREAD).apply { isDaemon = true } }
    private val ended = CountDownLatch(1)
    val handler = OSProcessHandler(FakeProcess(), "lldb", Charsets.UTF_8)

    val communicator = LldbCommunicator(handler).apply { attachToProcessHandler() }

    /**
     * What LLDB was told to do, in order: plain commands as written, a breakpoint question as the command it runs, another
     * question as its kind. Without the line that installs the question code, without markers and without what a question
     * adds in an LLDB without Python.
     */
    val commands: List<String>
        get() = written.mapNotNull { commandOf(it.line) }

    val breakpointCommands: List<String>
        get() = commands.filter { it.startsWith("breakpoint ") }

    fun writtenAtNanos(command: String): Long = written.first { commandOf(it.line) == command }.atNanos

    fun stdout(text: String) = print(text, ProcessOutputType.STDOUT)

    fun stderr(text: String) = print(text, ProcessOutputType.STDERR)

    /** Delivers at once if the script calls this, so its output comes before the end marker of the same command. */
    fun print(text: String, type: ProcessOutputType) {
        val deliver = { handler.notifyTextAvailable("$text\n", type) }
        if (Thread.currentThread().name == OUTPUT_THREAD) deliver() else outputThread.execute(deliver)
    }

    fun answerBreakpoint(question: Question, id: Int, locations: Int = 1, resolved: Int = locations) =
        stdout("\n" + breakpointAnswer(question.id, id, locations, resolved))

    fun answerStopCheck(question: Question, vararg ids: Int) =
        stdout("\n" + tagged(question.id, """{"ids": [${ids.joinToString()}]}"""))

    /** Waits until everything written and printed so far was handled, including what the script printed in return. */
    fun sync() = repeat(3) { outputThread.submit {}.get(WAIT_MS, TimeUnit.MILLISECONDS) }

    override fun close() {
        ended.countDown()
        outputThread.shutdownNow()
    }

    private fun lineWritten(line: String) {
        written += Written(line, System.nanoTime())
        val question = questionOf(line)
        if (question != null) questions += question
        if (ended.count == 0L) return
        outputThread.execute {
            val marker = END_MARKER.find(line) ?: PYTHON_PROBE.find(line)
            val apropos = APROPOS.find(line)
            when {
                apropos != null -> if (answersEndMarkers) {
                    stdout("(lldb) $line")
                    val word = apropos.groupValues[1]
                    stdout("No commands found pertaining to '$word'. Try 'help' to see a complete list of debugger commands.")
                }
                !hasPython && line.startsWith("script ") -> stderr(NO_PYTHON)
                question != null -> onQuestion(question)
                marker != null -> if (answersEndMarkers) handler.notifyTextAvailable(marker.groupValues[1] + "\n", ProcessOutputType.STDOUT)
                !line.startsWith(INSTALL_PREFIX) -> onCommand(line)
            }
        }
        commandOf(line)?.let(whenWritten)
    }

    private inner class FakeProcess : Process() {
        private val input = object : OutputStream() {
            private val line = ByteArrayOutputStream()

            @Synchronized
            override fun write(b: Int) {
                if (b != '\n'.code) {
                    line.write(b)
                    return
                }
                val text = line.toString(Charsets.UTF_8).trimEnd('\r')
                line.reset()
                lineWritten(text)
            }
        }

        override fun getOutputStream(): OutputStream = input
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = 0.also { ended.await() }
        override fun exitValue(): Int = if (ended.count == 0L) 0 else throw IllegalThreadStateException("still running")
        override fun destroy() = ended.countDown()
    }

    companion object {
        const val INSTALL_PREFIX = "script exec(__import__('base64')"
        const val NO_PYTHON =
            "error: Embedded script interpreter unavailable. LLDB was built without scripting language support."
        const val STOP_AT_1 = "* thread #1, stop reason = breakpoint 1.1"

        /** For what has to happen. Long, because it only passes in full when a test fails, and a CI machine can be very busy. */
        const val WAIT_MS = 30_000L

        const val OUTPUT_THREAD = "scripted LLDB output"
        private val QUESTION = Regex("""^script lldb\.hexana_ask\('([^']+)', *'([^']+)', *'([^']*)'\)$""")
        private val END_MARKER = Regex("""^script print\("(__HEXANA_END_\d+__)"\)$""")
        private val PYTHON_PROBE = Regex("""^script import base64; print\("(\w+)"\)$""")
        private val APROPOS = Regex("""^apropos (\S+)$""")
        private val PLAIN_NAME = Regex(""" --breakpoint-name hexana_\w+$""")
        private val PLAIN_LIST = Regex("""^breakpoint list( hexana_\w+| -v)?$""")

        fun tagged(questionId: String, json: String) = "__HEXANA_ANSWER_${questionId}__${json}__HEXANA_ANSWER_END__"

        fun breakpointAnswer(questionId: String, id: Int, locations: Int = 1, resolved: Int = locations) =
            tagged(questionId, """{"output": "Breakpoint $id: x", "id": $id, "locations": $locations, "resolved": $resolved}""")

        private fun questionOf(line: String): Question? {
            val (id, kind, argument) = QUESTION.find(line)?.destructured ?: return null
            return Question(id, kind, String(Base64.getDecoder().decode(argument), Charsets.UTF_8), line)
        }

        private fun commandOf(line: String): String? {
            val question = questionOf(line)
            return when {
                question != null -> if (question.kind == "breakpoint") question.argument else question.kind
                line.startsWith(INSTALL_PREFIX) || listOf(END_MARKER, PYTHON_PROBE, APROPOS, PLAIN_LIST).any { it.matches(line) } -> null
                else -> line.replace(PLAIN_NAME, "")
            }
        }
    }
}

/**
 * The breakpoints of an LLDB without Python, in the words of LLDB 22.1.0 from the wasi-sdk. Pass each command to [run].
 *
 * A new breakpoint gets one resolved location at its address, or the [lineAddress] for a line breakpoint.
 *
 * An LLDB with Python can use it to keep its breakpoints: [add] creates one without printing anything.
 */
internal class PlainLldbBreakpoints(private val lldb: ScriptedLldb) {
    var locations = 1
    var resolved = 1
    var lineAddress = 0x400000000000005EuL

    /** What an address breakpoint gets, if it is not the same as [locations] and [resolved]. */
    var addressLocations: Int? = null
    var addressResolved: Int? = null

    /** LLDB finds the code of a breakpoint without locations right after it answered that there is none. */
    var isLocationAddedAfterAnswer = false

    /** What the program prints before each line of LLDB. */
    var programOutput: () -> Unit = {}

    class Breakpoint(
        val id: Int,
        val name: String,
        val spec: String,
        val address: ULong,
        @Volatile var locations: Int,
        @Volatile var resolved: Int,
    )

    private val breakpoints = CopyOnWriteArrayList<Breakpoint>()
    private var lastId = 0

    val resolvedIds: List<Int>
        get() = breakpoints.filter { it.resolved > 0 }.map { it.id }

    fun run(command: String) {
        val set = SET.find(command)
        when {
            set != null -> set(set.groupValues[1], set.groupValues[2])
            command == "breakpoint list -v" -> list()
            command == "breakpoint list" -> {
                print("Current breakpoints:")
                breakpoints.forEach(::printSummary)
            }
            command.startsWith("breakpoint list ") -> list(command.substringAfter("breakpoint list "))
            command.startsWith("breakpoint delete ") -> {
                val id = command.substringAfter("breakpoint delete ").toInt()
                breakpoints.removeIf { it.id == id }
            }
        }
    }

    /** LLDB found the code of [id] later. */
    fun addLocation(id: Int) {
        val breakpoint = breakpoints.first { it.id == id }
        breakpoint.locations = 1
        breakpoint.resolved = 1
        print("1 location added to breakpoint $id")
    }

    fun add(spec: String, name: String = ""): Breakpoint {
        val address = ADDRESS.find(spec)?.groupValues?.get(1)?.toULong(16)
        val new = Breakpoint(
            ++lastId,
            name,
            spec,
            address ?: lineAddress,
            addressLocations?.takeIf { address != null } ?: locations,
            addressResolved?.takeIf { address != null } ?: resolved,
        )
        breakpoints += new
        return new
    }

    private fun set(spec: String, name: String) {
        val new = add(spec, name)
        val address = new.address
        if (new.locations == 0) {
            print("Breakpoint ${new.id}: no locations (pending).", "WARNING:  Unable to resolve breakpoint to any actual locations.")
        } else {
            print("Breakpoint ${new.id}: where = wasm-0`tick + 1, address = 0x${address.toString(16)}")
        }
    }

    private fun list(name: String) {
        val breakpoint = breakpoints.firstOrNull { it.name == name } ?: return
        printSummary(breakpoint)
        answered(breakpoint)
    }

    /** To be called after the answer about a new [breakpoint] was printed. */
    fun answered(breakpoint: Breakpoint) {
        if (isLocationAddedAfterAnswer && breakpoint.locations == 0) addLocation(breakpoint.id)
    }

    private fun printSummary(breakpoint: Breakpoint) {
        val resolved = if (breakpoint.resolved > 0) ", resolved = ${breakpoint.resolved}, hit count = 0" else ""
        val pending = if (breakpoint.locations == 0) " (pending)" else ""
        print(
            "${breakpoint.id}: ${breakpoint.spec}, locations = ${breakpoint.locations}$pending$resolved",
            "  Names:",
            "    ${breakpoint.name}",
            "",
        )
        if (breakpoint.locations > 0) {
            val address = "address = 0x${breakpoint.address.toString(16)}"
            print("  ${breakpoint.id}.1: where = wasm-0`tick + 1, $address, resolved, hit count = 0 ", "")
        }
    }

    private fun list() {
        print("Current breakpoints:")
        for (breakpoint in breakpoints) {
            print("${breakpoint.id}: ${breakpoint.spec}")
            if (breakpoint.locations == 0) continue
            print("    ${breakpoint.id}.1: ", "      module = wasm-0", "      compile unit = loop.c", "      function = tick")
            if ("file" in breakpoint.spec) print("      location = /src/loop.c:3:11")
            print("      address = 0x${breakpoint.address.toString(16)}", "      resolved = true", "      hit count = 0   ", "")
        }
    }

    private fun print(vararg lines: String) {
        for (line in lines) {
            programOutput()
            lldb.stdout(line)
        }
    }

    private companion object {
        val SET = Regex("""^breakpoint set (.+) --breakpoint-name (\S+)$""")
        val ADDRESS = Regex("""--address 0x([0-9a-f]+)""")
    }
}

/** Waits up to [timeoutMs] for [condition]. */
internal fun eventually(what: String, timeoutMs: Long = ScriptedLldb.WAIT_MS, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > end) throw AssertionError("not within $timeoutMs ms: $what")
        Thread.sleep(10)
    }
}
