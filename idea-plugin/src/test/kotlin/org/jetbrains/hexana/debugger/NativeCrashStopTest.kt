package org.jetbrains.hexana.debugger

import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.junit.Test

/** A crash of the program without a debugger. [NativeDebugLiveTest] has the same with a real one. */
class NativeCrashStopTest : NativeDebugTestCase() {
    /** The language plugin was installed while the project was open. */
    @Test
    fun crashStopsWhenProviderComesLater() {
        assumeSupportedSystem()
        val source = writeSource()
        val executable = writeExecutable("program")
        val adapter = ScriptedAdapter.create(folder, ScriptedAdapter.Mode.CRASH)
        useAdapter(adapter.script)
        provider.prepare = { LocalProgram(program(executable)) }
        val project = openProject()
        registerProvider()

        val session = debugWithSession(project)
        waitForPause(session)
        assertEquals(listOf("$source:1"), framesWithSource(session).map { it.place() })
        assertEquals("$source:1", session.currentPosition?.let { "${it.file.path}:${it.line}" })
        waitForReason(session, "Stopped: signal SIGABRT")

        assertNull(adapter.request("continue"))
        session.resume()
        waitForEnd(session)
        assertNotNull("the program was not told to go on", adapter.request("continue"))
    }
}
