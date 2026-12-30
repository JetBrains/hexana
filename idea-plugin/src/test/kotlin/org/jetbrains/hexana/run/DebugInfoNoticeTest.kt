package org.jetbrains.hexana.run

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.run.DebugInfoNotice.Kind
import org.jetbrains.hexana.shared.WasmDebugInfoLoad
import org.jetbrains.hexana.shared.WasmDebugInfoPart
import org.jetbrains.hexana.shared.WasmDebugInfoPart.INLINED_CALLS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.SOURCE_POSITIONS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.VARIABLES
import java.util.concurrent.CopyOnWriteArrayList

/** The message about debug info that Hexana could not read completely. */
class DebugInfoNoticeTest : BasePlatformTestCase() {
    private val shown = CopyOnWriteArrayList<Notification>()
    private val warnings = CopyOnWriteArrayList<String>()

    override fun setUp() {
        super.setUp()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                shown += notification
            }
        })
    }

    fun testUnreadSourcePositions() = assertShown(
        "Debug info of app.wasm is incomplete",
        "Not fully read: source positions. Line breakpoints and steps may not work. See the IDE log for details.",
        Kind.CDP, "app.wasm", load(SOURCE_POSITIONS),
    )

    fun testUnreadVariables() = assertShown(
        "Debug info of app.wasm is incomplete",
        "Not fully read: variables and types, inlined calls. " +
            "Breakpoint conditions that use variable names may not work. See the IDE log for details.",
        Kind.CDP, "app.wasm", load(INLINED_CALLS, VARIABLES),
    )

    /** One resolver reports the lines, the other one the variables. */
    fun testEverythingUnread() = assertShown(
        "Debug info of app.wasm is incomplete",
        "Not fully read: source positions, variables and types, inlined calls. Line breakpoints and steps may not work. " +
            "Breakpoint conditions that use variable names may not work. See the IDE log for details.",
        Kind.CDP, "app.wasm", load(VARIABLES, INLINED_CALLS), load(SOURCE_POSITIONS, VARIABLES),
    )

    fun testLldbSessionWithUnreadVariables() =
        assertShown("Debug info of app.wasm is incomplete", LLDB, Kind.LLDB, "app.wasm", load(VARIABLES))

    fun testLldbSessionWithUnreadSourcePositions() =
        assertShown("Debug info of app.wasm is incomplete", LLDB, Kind.LLDB, "app.wasm", load(SOURCE_POSITIONS))

    fun testLldbSessionWithBothUnread() =
        assertShown("Debug info of app.wasm is incomplete", LLDB, Kind.LLDB, "app.wasm", load(SOURCE_POSITIONS, VARIABLES))

    fun testAttachedModuleWithoutAFile() = assertShown(
        "Debug info of the attached module is incomplete",
        "Not fully read: source positions. Line breakpoints and steps may not work. See the IDE log for details.",
        Kind.CDP, null, load(SOURCE_POSITIONS),
    )

    fun testAttachedLldbSessionWithoutAFile() =
        assertShown("Debug info of the attached module is incomplete", LLDB, Kind.LLDB, null, load(VARIABLES))

    fun testSecondReportShowsNothing() {
        val notice = DebugInfoNotice(project, "app.wasm", Kind.CDP)
        report(notice, load(VARIABLES))
        report(notice, load(SOURCE_POSITIONS))
        assertEquals(1, shown.size)
        assertEquals(warnings.toString(), 1, warnings.size)
    }

    fun testCompleteDebugInfoShowsNothing() {
        val notice = DebugInfoNotice(project, "app.wasm", Kind.CDP)
        report(notice, load(), load())
        assertEmpty(shown)
        assertEmpty(warnings)

        report(notice, load(VARIABLES))
        assertEquals("a complete module before it does not count", 1, shown.size)
    }

    private fun assertShown(title: String, content: String, kind: Kind, fileName: String?, vararg loads: WasmDebugInfoLoad<*>) {
        report(DebugInfoNotice(project, fileName, kind), *loads)
        val notification = shown.single()
        assertEquals("hexana", notification.groupId)
        assertEquals(NotificationType.WARNING, notification.type)
        assertEquals(title, notification.title)
        assertEquals(content, notification.content)
        val warning = warnings.single()
        assertTrue("the first cause: $warning", CAUSE in warning)
        assertTrue("the number of failed units: $warning", "$FAILED_UNITS" in warning)
    }

    /** Collects what is shown, and the warnings of the log about it. */
    private fun report(notice: DebugInfoNotice, vararg loads: WasmDebugInfoLoad<*>) {
        LoggedErrorProcessor.executeWith<RuntimeException>(object : LoggedErrorProcessor() {
            override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                if ("org.jetbrains.hexana" in category) warnings += "$message ${t?.message}"
                return super.processWarn(category, message, t)
            }
        }) { notice.report(loads.toList()) }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun load(vararg missing: WasmDebugInfoPart): WasmDebugInfoLoad<Any> =
        if (missing.isEmpty()) {
            WasmDebugInfoLoad(Any(), emptySet(), 0, null)
        } else {
            WasmDebugInfoLoad(Any(), missing.toSet(), FAILED_UNITS, IllegalStateException(CAUSE))
        }

    private companion object {
        const val CAUSE = "no such form"
        const val FAILED_UNITS = 4711
        const val LLDB = "Hexana could not read part of the debug info. LLDB reads debug info on its own. If it cannot read this part " +
            "either, line breakpoints and variables may not work. See the IDE log for details."
    }
}
