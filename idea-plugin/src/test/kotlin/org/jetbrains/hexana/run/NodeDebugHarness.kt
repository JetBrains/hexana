package org.jetbrains.hexana.run

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.TimeUnit

/** Whether `node` is on PATH. Prints that [test] is skipped if not. */
internal fun nodeAvailable(test: String): Boolean {
    val available = try {
        ProcessBuilder("node", "--version").start().waitFor(10, TimeUnit.SECONDS)
    } catch (_: Exception) {
        false
    }
    if (!available) println("$test: node not on PATH, skipped")
    return available
}

/**
 * Runs [call] on an instance of [wasm] in `node --inspect-brk` with breakpoints at the
 * module offsets [breakpoints]. Calls [onBreakpoint] with the top frame of every pause at a
 * breakpoint, resumes after it, and returns when the program has finished.
 */
internal fun debugInNode(
    wasm: File,
    call: String,
    breakpoints: List<Int>,
    onBreakpoint: suspend (cdp: CdpClient, frame: Map<String, Any?>) -> Unit,
) {
    val harness = """
        const fs=require('fs');
        const buf=fs.readFileSync(${jsString(wasm.absolutePath)});
        (async()=>{
          const mod=await WebAssembly.compile(buf);
          const instance=await WebAssembly.instantiate(mod,{});
          console.log('program finished ->',$call);
        })();
    """.trimIndent()
    val process = ProcessBuilder("node", "--inspect-brk=0", "--eval", harness)
        .redirectErrorStream(false)
        .start()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
        val wsUrl = process.errorStream.bufferedReader().lineSequence()
            .mapNotNull { Regex("ws://\\S+").find(it)?.value }
            .firstOrNull() ?: error("no ws:// url from node --inspect-brk")

        runBlocking {
            withTimeout(30_000) {
                val cdp = CdpClient(scope)
                cdp.connect(wsUrl)

                // Pauses in order; null means that the program has printed its last line.
                val pauses = Channel<Map<String, Any?>?>(Int.MAX_VALUE)
                cdp.on("Debugger.paused") { params -> pauses.trySend(params) }
                cdp.on("Runtime.consoleAPICalled") { pauses.trySend(null) }
                val wasmScriptId = CompletableDeferred<String>()
                cdp.on("Debugger.scriptParsed") { params ->
                    val url = params["url"] as? String ?: return@on
                    val id = params["scriptId"] as? String ?: return@on
                    if (url.startsWith("wasm://")) wasmScriptId.complete(id)
                }

                cdp.send("Runtime.enable")
                cdp.send("Debugger.enable")
                cdp.send("Debugger.setInstrumentationBreakpoint", mapOf("instrumentation" to "beforeScriptExecution"))
                cdp.send("Runtime.runIfWaitingForDebugger")

                var bpSet = false
                while (true) {
                    val pause = pauses.receive() ?: break
                    val reason = pause["reason"] as? String
                    @Suppress("UNCHECKED_CAST")
                    val frames = pause["callFrames"] as? List<Map<String, Any?>> ?: emptyList()
                    val hit = (pause["hitBreakpoints"] as? List<*>)?.filterNotNull() ?: emptyList()

                    if (reason == "instrumentation") {
                        if (wasmScriptId.isCompleted && !bpSet) {
                            for (offset in breakpoints) {
                                cdp.send("Debugger.setBreakpoint", mapOf(
                                    "location" to mapOf(
                                        "scriptId" to wasmScriptId.await(),
                                        "lineNumber" to 0,
                                        "columnNumber" to offset,
                                    ),
                                ))
                            }
                            bpSet = true
                        }
                    } else if (bpSet && hit.isNotEmpty()) {
                        onBreakpoint(cdp, frames.first())
                    }
                    scope.launch { runCatching { cdp.send("Debugger.resume") } }
                }
                cdp.close()
            }
        }
    } finally {
        scope.cancel()
        process.destroyForcibly()
    }
}

/** Module offset of a paused wasm [frame]. */
internal fun pauseOffset(frame: Map<String, Any?>): Int {
    @Suppress("UNCHECKED_CAST")
    val location = frame["location"] as? Map<String, Any?> ?: error("no location")
    return (location["columnNumber"] as Number).toInt()
}

/** The id of the object with the wasm locals of a paused [frame]. */
@Suppress("UNCHECKED_CAST")
internal fun localScopeObjectId(frame: Map<String, Any?>): String {
    val scopeChain = frame["scopeChain"] as? List<Map<String, Any?>> ?: error("no scopeChain")
    return (scopeChain.first { it["type"] == "local" }["object"] as Map<String, Any?>)["objectId"] as String
}

/** Resolves the numeric value of wasm local [index] (`$var<index>`) from the local scope. */
internal suspend fun wasmLocalValue(cdp: CdpClient, localScopeObjectId: String, index: Int): Long? {
    @Suppress("UNCHECKED_CAST")
    val props = cdp.send("Runtime.getProperties", mapOf(
        "objectId" to localScopeObjectId, "ownProperties" to true,
    ))["result"] as? List<Map<String, Any?>> ?: return null
    val local = props.firstOrNull { it["name"] == "\$var$index" } ?: return null
    @Suppress("UNCHECKED_CAST")
    val objId = (local["value"] as? Map<String, Any?>)?.get("objectId") as? String ?: return null
    @Suppress("UNCHECKED_CAST")
    val inner = cdp.send("Runtime.getProperties", mapOf(
        "objectId" to objId, "ownProperties" to true,
    ))["result"] as? List<Map<String, Any?>> ?: return null
    @Suppress("UNCHECKED_CAST")
    val valueProp = inner.firstOrNull { it["name"] == "value" }?.get("value") as? Map<String, Any?>
    return (valueProp?.get("value") as? Number)?.toLong()
}

/** Reads [size] bytes at [address] from `memories[0]`, hex-encoded, with the plugin's read expression. */
internal suspend fun readMemoryHex(cdp: CdpClient, callFrameId: String, address: Long, size: Int): String {
    val expr = """(function(){
        var mem = memories[0].buffer;
        var arr = new Uint8Array(mem, $address, $size);
        var hex = '';
        for(var i=0;i<arr.length;i++){var b=arr[i].toString(16);hex+=(b.length<2?'0'+b:b);}
        return hex;
    })()"""
    @Suppress("UNCHECKED_CAST")
    val result = cdp.send("Debugger.evaluateOnCallFrame", mapOf(
        "callFrameId" to callFrameId,
        "expression" to expr,
        "returnByValue" to true,
    ))["result"] as? Map<String, Any?> ?: error("no evaluate result")
    return result["value"] as? String ?: error("no hex payload: $result")
}

private fun jsString(s: String): String = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"
