package org.jetbrains.hexana.firmware.run

import com.intellij.execution.process.ProcessHandler
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.startTestJvm
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Ends a child JVM that has started a sleeping process and looks whether that process survives.
 * The control cases show that it does survive when [registerNoOrphan] was not called.
 */
class FirmwareOrphanOnJvmExitTest {
    @Test
    fun registeredProcessEndsOnNormalExit() =
        assertFalse(sleeperSurvives(registered = true, terminated = false))

    @Test
    fun registeredProcessEndsOnTerminationSignal() =
        assertFalse(sleeperSurvives(registered = true, terminated = true))

    @Test
    fun controlUnregisteredProcessSurvivesNormalExit() =
        assertTrue(sleeperSurvives(registered = false, terminated = false))

    @Test
    fun controlUnregisteredProcessSurvivesTerminationSignal() =
        assertTrue(sleeperSurvives(registered = false, terminated = true))

    private fun sleeperSurvives(registered: Boolean, terminated: Boolean): Boolean {
        // On Windows destroy() kills the process and no JVM hook runs.
        if (terminated) assumeFalse(SystemInfo.isWindows)

        val child = FirmwareOrphanChild.start(
            if (registered) "register" else "none",
            if (terminated) "wait" else "exit",
        )
        var sleeper: ProcessHandle? = null
        try {
            val pid = checkNotNull(child.inputStream.bufferedReader().readLine()) { "The child JVM printed no process id" }
            sleeper = ProcessHandle.of(pid.trim().toLong()).orElse(null)
            if (terminated) child.destroy()
            check(child.waitFor(30, TimeUnit.SECONDS)) { "The child JVM did not end" }
            if (sleeper == null) return false
            return try {
                sleeper.onExit().get(5, TimeUnit.SECONDS)
                false
            } catch (_: TimeoutException) {
                true
            }
        } finally {
            child.destroyForcibly()
            sleeper?.destroyForcibly()
        }
    }
}

/** Main class of the child JVM, and of the sleeping process that it starts. */
internal object FirmwareOrphanChild {
    fun start(vararg args: String): Process = startTestJvm(FirmwareOrphanChild::class.java.name, args.toList())

    @JvmStatic
    fun main(args: Array<String>) {
        if (args[0] == "sleep") {
            Thread.sleep(60_000)
            return
        }
        val sleeper = start("sleep")
        if (args[0] == "register") {
            val handler = SleeperHandler(sleeper)
            registerNoOrphan(handler)
            // Without startNotify() destroyProcess() only queues its work.
            handler.startNotify()
        }
        println(sleeper.pid())
        System.out.flush()
        if (args[1] == "wait") Thread.sleep(60_000)
        System.exit(0)
    }

    private class SleeperHandler(private val sleeper: Process) : ProcessHandler() {
        override fun destroyProcessImpl() {
            sleeper.destroyForcibly()
            notifyProcessTerminated(0)
        }

        override fun detachProcessImpl() = notifyProcessDetached()
        override fun detachIsDefault() = false
        override fun getProcessInput(): OutputStream? = null
    }
}
