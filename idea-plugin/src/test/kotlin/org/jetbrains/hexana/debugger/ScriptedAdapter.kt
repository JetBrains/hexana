package org.jetbrains.hexana.debugger

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.system.exitProcess

/**
 * A debug adapter without a debugger, for the tests of the session. It stops at the first breakpoint that it gets, and
 * writes its process id and all requests to a file. The test starts it through a shell script that is in the registry
 * key for lldb-dap.
 */
class ScriptedAdapter private constructor(val script: Path, private val log: Path) {
    enum class Mode {
        /** Answers `launch` at once, as older versions of lldb-dap do. */
        LAUNCH_ANSWERED_FIRST,

        /** Answers `launch` after `configurationDone`, as the protocol says. */
        LAUNCH_ANSWERED_LAST,

        /** The program crashes in line 2, counted from 1, of the file `main.lang` beside it. Breakpoints are ignored. */
        CRASH,
        END_AT_ONCE,
    }

    private fun lines(): List<String> = if (Files.exists(log)) Files.readString(log).split('\n').dropLast(1) else emptyList()

    /** The process id of the last start. */
    val pid: Long? get() = lines().lastOrNull { it.startsWith("pid ") }?.removePrefix("pid ")?.toLong()
    val starts: Int get() = lines().count { it.startsWith("pid ") }
    val requests: List<JsonObject> get() = lines().filter { it.startsWith("{") }.map { JsonParser.parseString(it).asJsonObject }

    /** The log also has events of the client, such as `$/cancelRequest`. They have no command. */
    fun request(command: String): JsonObject? = requests.firstOrNull { it["command"]?.asString == command }

    /** Why the adapter ended: `disconnect` or `input closed`. Null while it runs, and when it was killed. */
    val endReason: String? get() = lines().lastOrNull { it.startsWith("end ") }?.removePrefix("end ")
    val isRunning: Boolean get() = pid?.let { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) } ?: false

    companion object {
        fun create(folder: Path, mode: Mode): ScriptedAdapter {
            val log = folder.resolve("adapter-$mode.log")
            val classpath = listOf(ScriptedAdapter::class.java, Gson::class.java, Unit::class.java)
                .map { PathManager.getJarPathForClass(it) ?: error("no jar of $it") }.distinct().joinToString(":")
            val java = Path.of(System.getProperty("java.home"), "bin", "java")
            val script = Files.writeString(
                folder.resolve("adapter-$mode"),
                "#!/bin/sh\nexec '$java' -cp '$classpath' ${ScriptedAdapterMain::class.java.name} $mode '$log'\n",
            )
            script.toFile().setExecutable(true)
            return ScriptedAdapter(script, log)
        }
    }
}

object ScriptedAdapterMain {
    private lateinit var log: Path

    /** Path and line, counted from 1, where the program stops. */
    private var stop: Pair<String, Int>? = null
    private var launch: JsonObject? = null

    @JvmStatic
    fun main(arguments: Array<String>) {
        val mode = ScriptedAdapter.Mode.valueOf(arguments[0])
        log = Path.of(arguments[1])
        record("pid ${ProcessHandle.current().pid()}")
        if (mode == ScriptedAdapter.Mode.END_AT_ONCE) return
        while (true) {
            val request = read(System.`in`) ?: return record("end input closed")
            record(request.toString())
            handle(request, mode)
        }
    }

    private fun handle(request: JsonObject, mode: ScriptedAdapter.Mode) {
        // On Stop the platform's client sometimes sends the event `$/cancelRequest`, which needs no answer.
        val command = request["command"]?.asString ?: return
        val arguments = request["arguments"] as? JsonObject ?: JsonObject()
        when (command) {
            "initialize" -> respond(request, json("supportsConfigurationDoneRequest" to true))
            "launch" -> {
                if (mode == ScriptedAdapter.Mode.LAUNCH_ANSWERED_LAST) launch = request else respond(request)
                if (mode == ScriptedAdapter.Mode.CRASH) {
                    stop = Path.of(arguments["program"].asString).resolveSibling("main.lang").toString() to 2
                }
                event("initialized")
            }
            "setBreakpoints" -> {
                val path = arguments["source"].asJsonObject["path"].asString
                val lines = arguments["breakpoints"].asJsonArray.map { it.asJsonObject["line"].asInt }
                if (mode != ScriptedAdapter.Mode.CRASH) lines.firstOrNull()?.let { stop = path to it }
                respond(request, json("breakpoints" to lines.mapIndexed { index, line ->
                    json("id" to index + 1, "verified" to true, "line" to line)
                }))
            }
            "configurationDone" -> {
                respond(request)
                launch?.let { respond(it) }
                if (mode == ScriptedAdapter.Mode.CRASH) {
                    // The fields that lldb-dap sends for a signal.
                    event(
                        "stopped",
                        json("reason" to "exception", "description" to "signal SIGABRT", "threadId" to 1, "allThreadsStopped" to true),
                    )
                } else if (stop != null) {
                    val ids = listOf(1)
                    event(
                        "stopped",
                        json("reason" to "breakpoint", "threadId" to 1, "allThreadsStopped" to true, "hitBreakpointIds" to ids),
                    )
                }
            }
            "threads" -> respond(request, json("threads" to listOf(json("id" to 1, "name" to "main"))))
            "stackTrace" -> {
                val (path, line) = stop!!
                val source = json("name" to path.substringAfterLast('/'), "path" to path)
                val frame = json("id" to 1, "name" to "main", "line" to line, "column" to 1, "source" to source)
                // The platform may ask for the frames in parts.
                val frames = if ((arguments["startFrame"]?.asInt ?: 0) == 0) listOf(frame) else emptyList()
                respond(request, json("stackFrames" to frames, "totalFrames" to 1))
            }
            "scopes" -> respond(request, json("scopes" to emptyList<Any>()))
            "continue" -> {
                respond(request, json("allThreadsContinued" to true))
                event("exited", json("exitCode" to 0))
                event("terminated")
            }
            "disconnect" -> {
                respond(request)
                record("end disconnect")
                exitProcess(0)
            }
            else -> respond(request)
        }
    }

    private fun json(vararg entries: Pair<String, Any>): JsonObject =
        JsonObject().apply { entries.forEach { (key, value) -> add(key, element(value)) } }

    private fun element(value: Any): JsonElement = when (value) {
        is JsonElement -> value
        is List<*> -> JsonArray().apply { value.forEach { add(element(it!!)) } }
        else -> Gson().toJsonTree(value)
    }

    private fun respond(request: JsonObject, body: JsonObject = JsonObject()) = send(
        json("type" to "response", "request_seq" to request["seq"], "success" to true, "command" to request["command"], "body" to body),
    )

    private fun event(name: String, body: JsonObject = JsonObject()) = send(json("type" to "event", "event" to name, "body" to body))

    private var sequence = 0

    private fun send(message: JsonObject) {
        message.addProperty("seq", ++sequence)
        val bytes = message.toString().toByteArray()
        System.out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray())
        System.out.write(bytes)
        System.out.flush()
    }

    private fun read(input: InputStream): JsonObject? {
        var length = 0
        while (true) {
            val line = buildString {
                while (true) {
                    val next = input.read()
                    if (next < 0) return null
                    if (next == '\n'.code) break
                    if (next != '\r'.code) append(next.toChar())
                }
            }
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        return JsonParser.parseString(String(input.readNBytes(length))).asJsonObject
    }

    private fun record(line: String) {
        Files.writeString(log, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
