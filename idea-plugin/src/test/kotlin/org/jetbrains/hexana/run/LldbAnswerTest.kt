package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.WAIT_MS

/** For which breakpoints has LLDB found code by now? Asked with Python and, without it, as `breakpoint list`. */
class LldbAnswerTest : UsefulTestCase() {

    private val question = LldbQuestion.resolvedBreakpoints

    fun testPython() {
        ScriptedLldb().use { lldb ->
            lldb.onQuestion = { lldb.answerStopCheck(it, 2, 5) }
            assertEquals(LldbAnswer(matchingBreakpointIds = listOf(2, 5)), lldb.communicator.ask(question, WAIT_MS))
            assertEquals(listOf("resolved-breakpoints"), lldb.commands)
        }
    }

    fun testPythonWithoutIds_isNone() {
        for (json in listOf("{}", """{"ids": []}""", """{"error": "KeyError('resolved-breakpoints')"}""")) {
            assertEquals(json, emptyList<Int>(), parseLldbAnswer(json)?.matchingBreakpointIds)
        }
        for (json in listOf("", "garbage", """{"ids": "x"}""")) assertNull(json, parseLldbAnswer(json))
    }

    fun testPlainCommand() {
        assertEquals(listOf("breakpoint list"), question.plainCommands("hexana_1"))
        ScriptedLldb(hasPython = false).use { lldb ->
            val breakpoints = PlainLldbBreakpoints(lldb)
            lldb.onCommand = breakpoints::run
            breakpoints.add("file = 'a.rs', line = 3")
            breakpoints.locations = 0
            breakpoints.resolved = 0
            breakpoints.add("file = 'b.rs', line = 3")
            assertEquals(listOf(1), lldb.communicator.ask(question, WAIT_MS)?.matchingBreakpointIds)
        }
    }

    /** Only a location that is set in the program counts. */
    fun testPlainList() {
        val list = """
            Current breakpoints:
            1: file = 'loop.c', line = 3, exact_match = 0, locations = 1, resolved = 1, hit count = 0
              1.1: where = wasm-0`tick + 1, address = 0x400000000000005e, resolved, hit count = 0

            2: file = 'other.c', line = 3, exact_match = 0, locations = 0 (pending)

            12: file = 'loop.c', line = 7, exact_match = 0, locations = 2, resolved = 2, hit count = 4
              12.1: where = wasm-0`tick + 1, address = 0x400000000000005e, resolved, hit count = 4
              12.2: where = wasm-0`tock + 1, address = 0x400000000000009e, resolved, hit count = 0

            13: file = 'loop.c', line = 9, exact_match = 0, locations = 1
              13.1: where = loop.wasm`tick + 1, address = loop.wasm[0x5e], unresolved, hit count = 0
        """.trimIndent().lines()
        assertEquals(listOf(1, 12), resolvedIn(list))
    }

    fun testUnreadablePlainList_isNone() {
        val garbage = listOf("error: x", "3: hello", "locations = 1, resolved = 1")
        for (lines in listOf(emptyList(), listOf("No breakpoints currently set."), garbage)) {
            assertEquals("$lines", emptyList<Int>(), resolvedIn(lines))
        }
    }

    private fun resolvedIn(lines: List<String>): List<Int> = parsePlainAnswer(question, "hexana_1", lines).matchingBreakpointIds
}
