package org.jetbrains.hexana.run

import com.intellij.openapi.util.SystemInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One message per session about incomplete debug info, and only after the debugger is connected. */
class DebugInfoSessionNoticeTest : DebugStartTestCase() {

    fun testWasmtime() = assertOneNoticeAfterLldbConnects(WasmEngine.WASMTIME)

    fun testWamr() = assertOneNoticeAfterLldbConnects(WasmEngine.WAMR)

    fun testWasmtimeWithIntactModule() {
        if (SystemInfo.isWindows) return
        debug(configuration(WasmEngine.WASMTIME, INTACT, fakeRuntime(WasmEngine.WASMTIME), connectingLldb().path))
        waitFor("LLDB is asked to connect") { isLldbAskedToConnect }
        letEventsPass()
        assertEmpty(debugInfoNotifications)
    }

    /** The variables and the source positions come from two resolvers. Both report the unread unit. */
    fun testNode() {
        if (SystemInfo.isWindows) return
        val connects = CountDownLatch(1)
        fakeNodeTarget(connects).use { target ->
            debug(configuration(WasmEngine.NODE_JS, INCOMPLETE, fakeProgram("node", "Debugger listening on ${target.url}")))
            waitFor("the debugger is enabled") { "Debugger.enable" in target.requests }
            letEventsPass()
            assertEmpty(debugInfoNotifications)

            connects.countDown()
            assertOneNotice(TITLE)
        }
    }

    fun testNodeWithIntactModule() {
        if (SystemInfo.isWindows) return
        fakeNodeTarget(CountDownLatch(0)).use { target ->
            debug(configuration(WasmEngine.NODE_JS, INTACT, fakeProgram("node", "Debugger listening on ${target.url}")))
            waitFor("the program runs") { "Runtime.runIfWaitingForDebugger" in target.requests }
            letEventsPass()
            assertEmpty(debugInfoNotifications)
        }
    }

    /** The page is reloaded, and Hexana reads the module from the target again. */
    fun testReloadedPage() = assertOneNoticeInAttachedSession(INCOMPLETE) { session ->
        session.navigate()
        session.process.useDebugInfo(WasmDebugFixtures.bytes(INCOMPLETE))
    }

    /** The first module was complete, the one after the reload is not. */
    fun testIncompleteModuleAfterReload() {
        val notice = DebugInfoNotice(project, null, DebugInfoNotice.Kind.CDP)
        attachedSession(WasmDebugFixtures.bytes(INTACT), notice).use { session ->
            session.start()
            letEventsPass()
            assertEmpty(debugInfoNotifications)

            session.navigate()
            session.process.useDebugInfo(WasmDebugFixtures.bytes(INCOMPLETE))
            assertOneNotice(ATTACHED_TITLE)
        }
    }

    /** Hexana has no file of the module, and the target does not give its bytes. */
    fun testAttachedTargetWithoutModuleBytes() = assertOneNoticeInAttachedSession(null) {}

    private fun assertOneNoticeAfterLldbConnects(engine: WasmEngine) {
        if (SystemInfo.isWindows) return
        val connects = newFile("connects")
        debug(configuration(engine, INCOMPLETE, fakeRuntime(engine), connectingLldb(connects).path))
        waitFor("LLDB is asked to connect") { isLldbAskedToConnect }
        letEventsPass()
        assertEmpty(debugInfoNotifications)

        check(connects.createNewFile())
        assertOneNotice(TITLE)
    }

    private fun assertOneNoticeInAttachedSession(module: String?, afterwards: (FakeCdpSession) -> Unit) {
        val notice = DebugInfoNotice(project, null, DebugInfoNotice.Kind.CDP)
        attachedSession(module?.let(WasmDebugFixtures::bytes), notice).use { session ->
            session.start()
            assertOneNotice(ATTACHED_TITLE)
            afterwards(session)
            assertOneNotice(ATTACHED_TITLE)
        }
    }

    private fun attachedSession(module: ByteArray?, notice: DebugInfoNotice) =
        FakeCdpSession(project, module, WasmEngine.BROWSER) { session, console, handler, url ->
            CdpDebugProcess(session, console, handler, url, WasmEngine.BROWSER, debugInfoNotice = notice)
        }

    /** Answers `Debugger.enable` after [connects]. */
    private fun fakeNodeTarget(connects: CountDownLatch) = FakeCdpTarget { method, _ ->
        if (method == "Debugger.enable") connects.await(10, TimeUnit.SECONDS)
        emptyMap()
    }

    private fun assertOneNotice(title: String) {
        waitFor("a message about the debug info") { debugInfoNotifications.isNotEmpty() }
        letEventsPass()
        assertSize(1, debugInfoNotifications)
        assertTrue(debugInfoNotifications.single(), debugInfoNotifications.single().startsWith("$title: "))
    }

    private companion object {
        const val INTACT = "c-dwarf5-O0"
        const val INCOMPLETE = "broken/unsupported-form"
        const val TITLE = "Debug info of unsupported-form.wasm is incomplete"
        const val ATTACHED_TITLE = "Debug info of the attached module is incomplete"
    }
}
