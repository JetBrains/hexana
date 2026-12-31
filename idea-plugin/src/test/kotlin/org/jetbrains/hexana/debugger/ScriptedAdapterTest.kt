package org.jetbrains.hexana.debugger

import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** The session with an adapter that needs no debugger, so it runs on every macOS and Linux computer. */
class ScriptedAdapterTest : NativeDebugTestCase() {
    private lateinit var source: Path
    private lateinit var executable: Path

    private fun openWithAdapter(mode: ScriptedAdapter.Mode): Pair<Project, ScriptedAdapter> {
        assumeSupportedSystem()
        registerProvider()
        source = writeSource()
        executable = writeExecutable("program")
        provider.prepare = { LocalProgram(program(executable)) }
        val adapter = ScriptedAdapter.create(folder, mode)
        useAdapter(adapter.script)
        return openProject() to adapter
    }

    private fun stopsAndEnds(mode: ScriptedAdapter.Mode) {
        val (project, _) = openWithAdapter(mode)
        addBreakpoint(project, source, 2)
        val session = debugWithSession(project)
        waitForPause(session)
        assertEquals(listOf("$source:2"), framesWithSource(session).map { it.place() })
        assertEquals("$source:2", session.currentPosition?.let { "${it.file.path}:${it.line}" })
        session.resume()
        waitForEnd(session)
    }

    @Test
    fun launchAnsweredBeforeConfiguration() = stopsAndEnds(ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)

    @Test
    fun launchAnsweredAfterConfiguration() = stopsAndEnds(ScriptedAdapter.Mode.LAUNCH_ANSWERED_LAST)

    /** The project is opened through a link, so there is a source map too. */
    @Test
    fun sendsLaunchArguments() {
        assumeSupportedSystem()
        registerProvider()
        val real = Files.createDirectory(folder.resolve("real"))
        val link = Files.createSymbolicLink(folder.resolve("link"), real)
        Files.writeString(real.resolve("main.lang"), "one\ntwo\nthree\n")
        val program = writeExecutable("program")
        provider.prepare = {
            val line = program(program, "one", "two words").withWorkingDirectory(real).withEnvironment("PROBE", "yes")
            LocalProgram(line, listOf("trap_a", "trap_b"))
        }
        val adapter = ScriptedAdapter.create(folder, ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        useAdapter(adapter.script)
        val project = openProject(link)
        addBreakpoint(project, link.resolve("main.lang"), 1)
        waitForPause(debugWithSession(project))

        val arguments = adapter.request("launch")!!["arguments"].asJsonObject
        assertEquals(program.toString(), arguments["program"].asString)
        assertEquals(listOf("one", "two words"), arguments.strings("args"))
        assertEquals(real.toString(), arguments["cwd"].asString)
        assertTrue("PROBE=yes" in arguments.strings("env"))
        assertEquals(
            listOf("settings set target.source-map \"$real\" \"$link\"", "breakpoint set --name trap_a --name trap_b"),
            arguments.strings("preRunCommands"),
        )
        assertEquals(SystemInfo.isLinux, arguments.has("initCommands"))
    }

    private fun JsonObject.strings(key: String) = this[key].asJsonArray.map { it.asString }

    // Two breakpoint types. Lines count from 0 here and from 1 in the requests.

    /** The lines of all breakpoints that the adapter got. */
    private fun ScriptedAdapter.breakpointLines(): Set<Int> = requests.filter { it["command"]?.asString == "setBreakpoints" }
        .flatMap { request -> request["arguments"].asJsonObject["breakpoints"].asJsonArray.map { it.asJsonObject["line"].asInt } }
        .toSet()

    private fun sendsOnlyBreakpointsOf(withOwnType: Boolean) {
        val (project, adapter) = openWithAdapter(ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        val ownType = registerLineType(OwnLineType())
        // An old breakpoint: the provider got its own type later. Now Hexana offers none in this line.
        val hexana = addBreakpoint(project, source, 1)
        val own = addBreakpoint(project, source, 2, ownType)
        if (withOwnType) provider.lineType = OwnLineType::class.java

        val session = debugWithSession(project)
        waitForPause(session)
        val line = if (withOwnType) 2 else 1
        assertEquals(setOf(line + 1), adapter.breakpointLines())
        assertEquals(listOf("$source:$line"), framesWithSource(session).map { it.place() })
        assertEquals("the unused breakpoint stays too", setOf(hexana, own), lineBreakpoints(project).toSet())
    }

    @Test
    fun sendsOnlyBreakpointsOfTheSessionsType() = sendsOnlyBreakpointsOf(withOwnType = true)

    @Test
    fun sendsOnlyHexanasBreakpointsWithoutOwnType() = sendsOnlyBreakpointsOf(withOwnType = false)

    @Test
    fun firstProviderDecidesTheType() {
        val (project, adapter) = openWithAdapter(ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        val second = object : FakeProvider() {}
        registerProvider(second)
        addBreakpoint(project, source, 1, registerLineType(OwnLineSubtype()))
        addBreakpoint(project, source, 2, registerLineType(OwnLineType()))
        provider.lineType = OwnLineType::class.java
        second.lineType = OwnLineSubtype::class.java

        val messages = logged { waitForPause(debugWithSession(project)) }
        assertEquals(setOf(3), adapter.breakpointLines())
        assertEquals(1, provider.prepared.get())
        assertEquals(0, second.prepared.get())
        val names = listOf(provider, second).map { it.javaClass.name }
        assertTrue("no warning with $names: $messages", messages.any { message -> names.all { it in message } })
    }

    /** Only the enabled breakpoints of the session's type add their linked folders. */
    @Test
    fun sourceMapUsesOwnType() {
        assumeSupportedSystem()
        registerProvider()
        val ownType = registerLineType(OwnLineType())
        val program = writeExecutable("program")
        provider.prepare = { LocalProgram(program(program)) }
        val adapter = ScriptedAdapter.create(folder, ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        useAdapter(adapter.script)
        val project = openProject(Files.createDirectory(folder.resolve("project")))

        fun linkedSource(name: String): Path {
            val real = Files.createDirectory(folder.resolve("real-$name"))
            Files.writeString(real.resolve("main.lang"), "one\ntwo\nthree\n")
            return Files.createSymbolicLink(folder.resolve("link-$name"), real).resolve("main.lang")
        }
        addBreakpoint(project, linkedSource("hexana"), 1)
        addBreakpoint(project, linkedSource("own"), 1, ownType)
        addBreakpoint(project, linkedSource("disabled"), 1, ownType) { it.isEnabled = false }
        provider.lineType = OwnLineType::class.java

        waitForPause(debugWithSession(project))
        assertEquals(
            listOf("settings set target.source-map \"${folder.resolve("real-own")}\" \"${folder.resolve("link-own")}\""),
            adapter.request("launch")!!["arguments"].asJsonObject.strings("preRunCommands"),
        )
    }

    @Test
    fun adapterEndsAtOnce() {
        val (project, broken) = openWithAdapter(ScriptedAdapter.Mode.END_AT_ONCE)
        // The platform logs an error about the closed stream.
        ignoringErrors {
            val session = debugWithSession(project)
            waitForEnd(session)
            waitUntil("the adapter was not started") { broken.starts == 1 }
            session
        }

        val adapter = ScriptedAdapter.create(folder, ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        useAdapter(adapter.script)
        addBreakpoint(project, source, 1)
        waitForPause(debugWithSession(project))
    }

    @Test
    fun stopDisconnects() {
        val (project, adapter) = openWithAdapter(ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST)
        // No breakpoint: the program "runs" until the adapter is told to disconnect.
        val session = debugWithSession(project)
        waitUntil("the program does not run") { adapter.request("configurationDone") != null }
        assertTrue(adapter.isRunning)
        assertNull(adapter.request("disconnect"))
        session.stop()
        waitUntil("no disconnect") { adapter.request("disconnect") != null }
        waitUntil("the adapter still runs") { !adapter.isRunning }
        // The platform kills an adapter that ignores the request, so the end alone proves little.
        assertEquals("disconnect", adapter.endReason)
        waitForEnd(session)
    }
}
