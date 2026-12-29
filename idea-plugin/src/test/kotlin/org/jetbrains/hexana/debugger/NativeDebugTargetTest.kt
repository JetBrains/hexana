package org.jetbrains.hexana.debugger

import com.intellij.execution.configurations.GeneralCommandLine
import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.jetbrains.hexana.debugger.local.LldbDapLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeDebugTargetTest {
    private val line = GeneralCommandLine("/program")

    @Test
    fun acceptsFunctionNames() {
        val names = listOf("__blood_trap_overflow", "\$s4main4trapyyF", ".Lpanic", "rt::panic", "a1")
        assertEquals(names, LocalProgram(line, names).stopAtFunctions)
    }

    /** The names become a part of an LLDB command. */
    @Test
    fun refusesWhatCouldChangeTheCommand() {
        val bad = listOf("", " ", "a b", "a\"b", "a'b", "a`b", "a;b", "a\nb", "a\n", "-a", "--name", "1a", "a*", "a\\b")
        for (name in bad) {
            assertThrows("'$name' was accepted", IllegalArgumentException::class.java) { LocalProgram(line, listOf("ok", name)) }
        }
    }

    /** Otherwise names that were never checked would reach the LLDB command. */
    @Test
    fun keepsItsOwnCopyOfTheNames() {
        val names = mutableListOf("first", "second")
        val target = LocalProgram(line, names)

        names[0] = "a b"
        names.add("x --shlib y")

        assertEquals(listOf("first", "second"), target.stopAtFunctions)
        assertEquals(
            listOf("breakpoint set --name first --name second"),
            LldbDapLaunch.arguments(target, emptyList(), isLinux = false)["preRunCommands"],
        )
        // Java code can call the changing methods of the returned list.
        @Suppress("UNCHECKED_CAST")
        val returned = target.stopAtFunctions as java.util.List<String>
        assertThrows(UnsupportedOperationException::class.java) { returned.add("a b") }
    }

    @Test
    fun stopsNowhereByDefault() {
        assertEquals(emptyList<String>(), LocalProgram(line).stopAtFunctions)
    }
}
