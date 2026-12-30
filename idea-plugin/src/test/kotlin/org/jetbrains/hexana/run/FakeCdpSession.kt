package org.jetbrains.hexana.run

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.project.Project
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JPanel

/**
 * A real [CdpDebugProcess] whose target runs [module], but in a [FakeCdpTarget]. Without more arguments it is a session
 * that was attached without a local file, so Hexana reads the module from the target.
 *
 * Local N has the value 4096 + 256 * N, and the byte at an address of the memory is the address modulo 251, so a value
 * says where it was read.
 */
internal class FakeCdpSession(
    project: Project,
    module: ByteArray?,
    engine: WasmEngine = WasmEngine.NODE_JS,
    createProcess: (XDebugSession, ExecutionConsole, ProcessHandler, url: String) -> CdpDebugProcess =
        { session, console, handler, url -> CdpDebugProcess(session, console, handler, url, engine) },
) : AutoCloseable {
    private val codeStart = if (module == null) 0 else WasmDebugFixtures.codeStart(module).toInt()
    private val pauses = CopyOnWriteArrayList<XSuspendContext>()
    private var isStopped = false

    val errors = CopyOnWriteArrayList<String>()

    val target: FakeCdpTarget = FakeCdpTarget { method, params ->
        when (method) {
            "Debugger.enable" -> emptyMap<String, Any?>().also { scriptParsed() }
            "Debugger.getScriptSource" ->
                if (module == null) emptyMap() else mapOf("scriptSource" to "", "bytecode" to Base64.getEncoder().encodeToString(module))
            "Runtime.getProperties" -> mapOf("result" to properties(params["objectId"] as String))
            "Debugger.evaluateOnCallFrame" ->
                mapOf("result" to mapOf("type" to "string", "value" to memory(params["expression"] as String)))
            else -> emptyMap()
        }
    }

    private val session = fake<XDebugSession> { name, arguments ->
        when (name) {
            "getProject" -> project
            "isStopped" -> isStopped
            "stop" -> isStopped = true
            "reportError" -> errors += "${arguments[0]}"
            "positionReached" -> pauses += arguments[0] as XSuspendContext
            else -> null
        }
    }

    val process: CdpDebugProcess

    init {
        val panel = JPanel()
        val console = fake<ExecutionConsole> { name, _ -> if (name == "getComponent") panel else null }
        process = createProcess(session, console, RunningTarget().apply { startNotify() }, target.url)
    }

    /** Connects and waits until the program would run. */
    fun start(): FakeCdpSession {
        process.sessionInitialized()
        waitFor("the debugger is connected: $errors") { "Runtime.runIfWaitingForDebugger" in target.requests || errors.isNotEmpty() }
        if (errors.isNotEmpty()) throw AssertionError("$errors")
        return this
    }

    /** What the Frames view lists after a stop in [function] at [offset], which counts from the content of the code section. */
    fun framesAt(function: String, offset: Int): List<XStackFrame> {
        val before = pauses.size
        val frame = mapOf(
            "functionName" to function,
            "callFrameId" to "frame",
            "location" to mapOf("scriptId" to SCRIPT, "lineNumber" to 0, "columnNumber" to codeStart + offset),
            "scopeChain" to listOf(mapOf("type" to "local", "object" to mapOf("type" to "object", "objectId" to "locals"))),
        )
        target.send("Debugger.paused", mapOf("reason" to "other", "hitBreakpoints" to emptyList<String>(), "callFrames" to listOf(frame)))
        waitFor("the session is paused in $function") { pauses.size > before }
        return pauses.last().activeExecutionStack!!.frames()
    }

    /** Reloads the page. The same module gets loaded again. */
    fun navigate() {
        target.send("Runtime.executionContextsCleared")
        scriptParsed()
    }

    private fun scriptParsed(): Unit =
        target.send("Debugger.scriptParsed", mapOf("scriptId" to SCRIPT, "url" to "wasm://wasm/1", "scriptLanguage" to "WebAssembly"))

    override fun close() {
        isStopped = true
        process.stop()
        target.close()
    }

    private fun waitFor(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun properties(objectId: String): List<Map<String, Any?>> =
        if (objectId == "locals") {
            List(LOCALS) {
                val value = mapOf("type" to "object", "subtype" to "wasmvalue", "description" to "i32", "objectId" to "$it")
                mapOf("name" to "\$var$it", "value" to value)
            }
        } else {
            listOf(mapOf("name" to "value", "value" to mapOf("type" to "number", "value" to localValue(objectId.toInt()))))
        }

    private fun memory(expression: String): String {
        val (address, size) = checkNotNull(MEMORY_READ.find(expression)) { expression }.destructured
        return (address.toInt() until address.toInt() + size.toInt()).joinToString("") { "%02x".format(it % 251) }
    }

    /** The process of the target, which runs until the session ends. */
    private class RunningTarget : ProcessHandler() {
        override fun destroyProcessImpl() = notifyProcessTerminated(0)
        override fun detachProcessImpl() = notifyProcessDetached()
        override fun detachIsDefault(): Boolean = false
        override fun getProcessInput(): OutputStream? = null
    }

    companion object {
        /** Every paused function has this many locals. */
        const val LOCALS = 8
        private const val SCRIPT = "7"
        private val MEMORY_READ = Regex("""new Uint8Array\(mem, (\d+), (\d+)\)""")

        fun localValue(index: Int): Int = 4096 + 256 * index
        fun rawLocal(index: Int): String = "\$var$index = ${localValue(index)}"

        /** The value of an `int` at [address]. */
        fun intAt(address: Int): Int = (0..3).sumOf { ((address + it) % 251) shl (8 * it) }
    }
}
