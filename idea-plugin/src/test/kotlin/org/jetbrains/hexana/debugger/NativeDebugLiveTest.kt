package org.jetbrains.hexana.debugger

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Icon

/**
 * A real lldb-dap and a real program: C, with debug information that names a `.blood` file. They run only with
 * `-PrequireLldbDap`, because a computer can have the tools and still not allow debugging, such as a container without
 * ptrace or macOS without developer mode. With the property a missing lldb-dap or C compiler fails them.
 */
class NativeDebugLiveTest : NativeDebugTestCase() {
    /** Lines count from 0, as in the platform. */
    private val sumLine = 1
    private val returnLine = 2
    private val callOfAddLine = 6
    private val overflowLine = 9
    private val abortLine = 10

    private val blood = """
        static int add(int a, int b) {
          int sum = a + b;
          return sum;
        }
        int main(int argc, char **argv) {
          int total = 0;
          for (int i = 1; i < 3; i++) total = add(total + 10, i);
          printf("total=%d argc=%d env=%s\n", total, argc, getenv("PROBE") ? getenv("PROBE") : "none");
          fflush(stdout);
          if (argc > 1 && argv[1][0] == 't') __blood_trap_overflow();
          if (argc > 1 && argv[1][0] == 's') abort();
          if (argc > 1 && argv[1][0] == 'w') sleep(60);
          return 7;
        }
    """.trimIndent() + "\n"

    private lateinit var real: Path
    private lateinit var executable: Path

    private fun prepareProgram(vararg arguments: String, stopAtFunctions: List<String> = emptyList(), realName: String = "real") {
        assumeSupportedSystem()
        assumeTools()
        registerProvider()
        real = Files.createDirectory(folder.resolve(realName))
        val source = Files.writeString(real.resolve("main.blood"), blood)
        val inC = source.toString().replace("\\", "\\\\").replace("\"", "\\\"")
        // The runtime of the language, and then the lines of main.blood.
        val c = """
            #include <stdio.h>
            #include <stdlib.h>
            #include <unistd.h>
            __attribute__((noinline,noreturn)) void __blood_trap_overflow(void) { exit(101); }
            #line 1 "$inC"
        """.trimIndent() + "\n" + blood
        val cFile = Files.writeString(real.resolve("demo.c"), c)
        executable = real.resolve("demo")
        val compiler = ProcessBuilder(cCompiler(), "-g", "-O0", "-o", executable.toString(), cFile.toString())
            .redirectErrorStream(true).start()
        val output = compiler.inputStream.bufferedReader().readText()
        assertEquals(output, 0, compiler.waitFor())
        provider.prepare = {
            LocalProgram(program(executable, *arguments).withEnvironment("PROBE", "yes"), stopAtFunctions)
        }
    }

    private fun cCompiler(): String? = PathEnvironmentVariableUtil.findInPath("cc")?.path

    /** Asks the computer directly, not Hexana, so that a broken search in Hexana fails the tests instead of skipping them. */
    private fun assumeTools() {
        assumeTrue("Runs only with -PrequireLldbDap", System.getProperty("hexana.requireLldbDap") == "true")
        val places = mutableListOf("/Library/Developer/CommandLineTools/usr/bin/lldb-dap")
        for (prefix in listOf("/opt/homebrew", "/usr/local")) for (keg in listOf("lldb", "llvm")) places += "$prefix/opt/$keg/bin/lldb-dap"
        for (version in 1..99) places += listOf("/usr/bin/lldb-dap-$version", "/usr/lib/llvm-$version/bin/lldb-dap")
        val xcodeSelect = Path.of("/usr/bin/xcode-select")
        if (Files.exists(xcodeSelect)) {
            val process = ProcessBuilder(xcodeSelect.toString(), "-p").start()
            places += process.inputStream.bufferedReader().readText().trim() + "/usr/bin/lldb-dap"
        }
        val lldbDap = PathEnvironmentVariableUtil.findInPath("lldb-dap") != null || places.any { Files.isExecutable(Path.of(it)) }
        val missing = listOfNotNull("lldb-dap".takeIf { !lldbDap }, "a C compiler".takeIf { cCompiler() == null })
        assertEquals("needed because of -PrequireLldbDap, but not installed", emptyList<String>(), missing)
    }

    @Test
    fun breakpointFrameVariablesStepOutputExit() {
        prepareProgram("x")
        val project = openProject(real)
        val source = real.resolve("main.blood")
        addBreakpoint(project, source, sumLine)
        val session = debugWithSession(project)

        // First call: add(0 + 10, 1)
        waitForPause(session)
        val frames = framesWithSource(session)
        assertEquals(listOf("$source:$sumLine", "$source:$callOfAddLine"), frames.map { it.place() })
        val before = locals(frames.first())
        assertEquals("10" to "1", before["a"] to before["b"])
        assertTrue("sum" in before)

        stepOver(session)
        assertEquals("$source:$returnLine", framesWithSource(session).first().place())
        assertEquals("11", locals(framesWithSource(session).first())["sum"])

        // Second call: add(11 + 10, 2)
        session.resume()
        waitUntil("no second stop") { session.isStopped || session.isPaused && session.currentPosition?.line == sumLine }
        val second = locals(framesWithSource(session).first())
        assertEquals("21" to "2", second["a"] to second["b"])

        session.resume()
        waitForEnd(session)
        waitUntil("no output and exit status in the console") {
            val text = consoleText(session)
            "total=23 argc=2 env=yes" in text && "exited with status = 7" in text
        }
    }

    /** The compiler writes real paths into the debug information, the project has the link. */
    @Test
    fun symlinkedProject() {
        prepareProgram("x")
        val link = Files.createSymbolicLink(folder.resolve("link"), real)
        val project = openProject(link)
        val source = link.resolve("main.blood")
        addBreakpoint(project, source, sumLine)
        val session = debugWithSession(project)
        waitForPause(session)
        assertEquals(listOf("$source:$sumLine", "$source:$callOfAddLine"), framesWithSource(session).map { it.place() })
    }

    /** The real path goes into an LLDB command, the path of the project too. */
    @Test
    fun symlinkedProjectWithSpecialCharacters() {
        prepareProgram("x", realName = """real "q" \b `t` ${'$'}d 'a'""")
        val link = Files.createSymbolicLink(folder.resolve("""link "q" `t`"""), real)
        val project = openProject(link)
        val source = link.resolve("main.blood")
        addBreakpoint(project, source, sumLine)
        val session = debugWithSession(project)
        waitForPause(session)
        assertEquals(listOf("$source:$sumLine", "$source:$callOfAddLine"), framesWithSource(session).map { it.place() })
    }

    @Test
    fun stopsAtRuntimeFailure() {
        prepareProgram("trap", stopAtFunctions = listOf("no_such_function", "__blood_trap_overflow"))
        val session = debugWithSession(openProject(real))
        waitForPause(session)
        val places = framesWithSource(session).map { it.place() }
        assertTrue("the top frame is not in the runtime: $places", places.first().startsWith("${real.resolve("demo.c")}:"))
        assertEquals("${real.resolve("main.blood")}:$overflowLine", places[1])
        session.resume()
        waitForEnd(session)
    }

    @Test
    fun withoutListedFunctionsProgramJustEnds() {
        prepareProgram("trap")
        val session = debugWithSession(openProject(real))
        waitForEnd(session)
        waitUntil("no exit status in the console") { "exited with status = 101" in consoleText(session) }
    }

    @Test
    fun crash() {
        prepareProgram("signal")
        val session = debugWithSession(openProject(real))
        waitForPause(session)
        val places = framesWithSource(session).map { it.place() }
        assertTrue("$places", "${real.resolve("main.blood")}:$abortLine" in places)
    }

    @Test
    fun stopEndsProgram() {
        prepareProgram("wait")
        fun running() = ProcessHandle.allProcesses().anyMatch { it.info().command().orElse("") == executable.toString() }
        val session = debugWithSession(openProject(real))
        waitUntil("the program does not run") { "total=" in consoleText(session) }
        assertTrue("the program is not among the processes, so this test proves nothing", running())
        session.stop()
        waitUntil("the program still runs") { !running() }
        waitForEnd(session)
    }

    private fun stepOver(session: XDebugSession) {
        val pauses = AtomicInteger()
        session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() {
                pauses.incrementAndGet()
            }
        }, testRootDisposable)
        session.stepOver(false)
        waitUntil("the step does not end") { pauses.get() == 1 }
    }

    /** Name and value of the variables in the group "Locals". */
    private fun locals(frame: XStackFrame): Map<String, String> {
        val top = children { frame.computeChildren(it) }
        val groups = (0 until top.topGroups.size).map { top.topGroups[it] }
        val group = groups.firstOrNull { it.name == "Locals" } ?: error("no Locals in ${groups.map { it.name }}")
        val values = children { group.computeChildren(it) }
        return (0 until values.size()).associate { values.getName(it) to text(values.getValue(it)) }
    }

    private fun children(compute: (XCompositeNode) -> Unit): XValueChildrenList {
        var result: XValueChildrenList? = null
        var error: String? = null
        compute(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                result = children
            }

            @Deprecated("Deprecated in the platform")
            override fun tooManyChildren(remaining: Int) = Unit
            override fun setAlreadySorted(alreadySorted: Boolean) = Unit
            override fun setErrorMessage(errorMessage: String) {
                error = errorMessage
            }

            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = setErrorMessage(errorMessage)
            override fun setMessage(
                message: String,
                icon: Icon?,
                attributes: com.intellij.ui.SimpleTextAttributes,
                link: XDebuggerTreeNodeHyperlink?,
            ) = Unit
        })
        waitUntil("no variables") { result != null || error != null }
        return result ?: error("variables: $error")
    }

    private fun text(value: XValue): String {
        var text: String? = null
        value.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                text = value
            }

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                val result = StringBuilder()
                presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
                    override fun renderValue(value: String) = append(value)
                    override fun renderValue(value: String, key: com.intellij.openapi.editor.colors.TextAttributesKey) = append(value)
                    override fun renderStringValue(value: String) = append(value)
                    override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) =
                        append(value)
                    override fun renderNumericValue(value: String) = append(value)
                    override fun renderKeywordValue(value: String) = append(value)
                    override fun renderComment(comment: String) = append(comment)
                    override fun renderSpecialSymbol(symbol: String) = append(symbol)
                    override fun renderError(error: String) = append(error)
                    private fun append(part: String) {
                        result.append(part)
                    }
                })
                text = result.toString()
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
        waitUntil("no value") { text != null }
        return text!!
    }
}
