package org.jetbrains.hexana.run

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import org.jetbrains.hexana.run.WasmRuntimeConfigurable.WasiSdkItem
import org.jetbrains.hexana.wasisdk.WasiSdkInstallResult
import java.awt.Component
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JList

/** The group Debugger of the settings page: the choice of a wasi-sdk, the LLDB path and the lines that name the used LLDB. */
class WasmRuntimeConfigurableTest : WasmLldbTestCase() {

    // ── choosing a wasi-sdk ───────────────────────────────────────────────────

    fun testAChosenWasiSdkIsUsedAfterApply() {
        val lldb = installWasiSdk(33)
        val page = Page()
        page.assertLines(foundHere())

        page.select(WASI_SDK_33)

        page.assertLines("Wasm debugging will use $lldb from the chosen wasi-sdk 33.0.")
        assertEquals("hint of the path field", lldb, page.pathHint)
        assertTrue(page.isModified)
        assertNull("nothing is stored before Apply", storage.activeVersion())

        page.apply()

        assertEquals(33, storage.activeVersion())
        assertTrue("the LLDB path is not written", settings.lldbPathInUi.isNullOrEmpty())
        assertEquals(lldb, settings.effectiveLldbPath())
        assertFalse(page.isModified)
    }

    fun testTheChoiceCanBeUndone() {
        installWasiSdk(33)
        storage.setActiveVersion(33)
        val page = Page()
        assertEquals(WASI_SDK_33, page.selected)
        assertFalse("an untouched page", page.isModified)

        page.select(NOT_USED)

        page.assertLines(foundHere())
        assertTrue(page.isModified)
        page.apply()
        assertNull(storage.activeVersion())
        assertFalse(page.isModified)
        assertEquals(NOT_USED, Page().selected)
    }

    fun testItemsAreOrdered() {
        installWasiSdk(33)
        installWasiSdk(35)

        assertEquals(listOf(NOT_USED, "wasi-sdk 35.0", WASI_SDK_33, DOWNLOAD), Page().items)
    }

    fun testWithoutAnyVersion() {
        val page = Page()

        assertEquals(listOf("No wasi-sdk installed", DOWNLOAD), page.items)
        assertEquals("No wasi-sdk installed", page.selected)
        page.assertLines(foundHere())
        assertFalse(page.isModified)
        assertFalse("the old button is gone", "Use as LLDB path" in page.buttons)
    }

    fun testWithoutAnyLldb() {
        removeDefaultLldb()
        val page = Page()

        page.assertLines("No LLDB was found on this computer. To debug Wasm, download a wasi-sdk or set an LLDB path.")
    }

    /** The default LLDB can be a search on PATH: not on the EDT, and nothing is claimed until it has ended. */
    fun testTheDefaultLldbIsSearchedOffTheEdt() {
        val search = CountDownLatch(1)
        val searchedOnEdt = CopyOnWriteArrayList<Boolean>()
        WasmDebugRunner.defaultLldbLookup = {
            searchedOnEdt += ApplicationManager.getApplication().isDispatchThread
            search.await(10, TimeUnit.SECONDS)
            defaultLldb
        }

        val page = Page(awaitDefaultLldb = false)

        page.assertLines()
        assertEquals("hint of the path field", "", page.pathHint)

        search.countDown()
        page.awaitDefaultLldb()

        page.assertLines(foundHere())
        assertEquals("hint of the path field", defaultLldb, page.pathHint)
        assertEquals(listOf(false), searchedOnEdt.toList())
    }

    // ── an LLDB path is set ───────────────────────────────────────────────────

    fun testAPathWinsOverTheWasiSdkUntilItIsCleared() {
        val lldb = installWasiSdk(33)
        storage.setActiveVersion(33)
        val typed = script("lldb", "exit 0")
        settings.lldbPathInUi = typed
        val page = Page()

        page.assertLines(fromPath(typed), "wasi-sdk 33.0 is not used because an LLDB path is set.", link = true)
        assertFalse("an untouched page", page.isModified)

        page.clearPath()

        assertEquals("", page.path)
        page.assertLines("Wasm debugging will use $lldb from the chosen wasi-sdk 33.0.")
        assertTrue(page.isModified)
        assertEquals("nothing is stored before Apply", typed, settings.lldbPathInUi)

        page.reset()

        assertEquals(typed, page.path)
        page.assertLines(fromPath(typed), "wasi-sdk 33.0 is not used because an LLDB path is set.", link = true)
        assertFalse(page.isModified)
    }

    fun testTheLinesFollowTheTypedPath() {
        val page = Page()

        page.path = "  /a<b>&c/lldb "
        page.assertLines(fromPath("/a<b>&c/lldb"))

        page.path = "  "
        page.assertLines(foundHere())
    }

    fun testAPathToTheLldbOfTheChosenWasiSdk() {
        val lldb = installWasiSdk(33)
        installWasiSdk(35)
        storage.setActiveVersion(33)
        settings.lldbPathInUi = lldb
        val page = Page()
        val same = "This is the LLDB of the chosen wasi-sdk 33.0. While the path is set, choosing another version has no effect."

        page.assertLines(fromPath(lldb), same, link = true)
        assertFalse("an untouched page", page.isModified)

        page.select("wasi-sdk 35.0")
        page.assertLines(fromPath(lldb), "wasi-sdk 35.0 is not used because an LLDB path is set.", link = true)

        page.select(WASI_SDK_33)
        page.assertLines(fromPath(lldb), same, link = true)
        page.clearPath()
        page.assertLines("Wasm debugging will use $lldb from the chosen wasi-sdk 33.0.")
    }

    fun testABareCommandThatIsTheLldbOfTheChosenWasiSdk() {
        installWasiSdkWithCommand(33)

        assertBareCommand(
            COMMAND, commandFile,
            "This is the LLDB of the chosen wasi-sdk 33.0. While the path is set, choosing another version has no effect.",
        )
    }

    fun testABareCommandThatIsAnotherLldb() {
        installWasiSdk(33)

        assertBareCommand(COMMAND, commandFile, "wasi-sdk 33.0 is not used because an LLDB path is set.")
    }

    fun testABareCommandThatIsNotOnPathStaysAsTyped() {
        installWasiSdk(33)

        assertBareCommand(UNKNOWN_COMMAND, UNKNOWN_COMMAND, "wasi-sdk 33.0 is not used because an LLDB path is set.")
    }

    /** PATH is not searched on the EDT: right after opening, the page knows only what was typed. */
    private fun assertBareCommand(command: String, shownPath: String, aboutWasiSdk: String) {
        storage.setActiveVersion(33)
        settings.lldbPathInUi = command
        val page = Page(awaitDefaultLldb = false)
        page.assertLines(fromPath(command), link = true)

        PlatformTestUtil.waitWithEventsDispatching("no line about the wasi-sdk", { aboutWasiSdk in page.text }, 10)

        page.assertLines(fromPath(shownPath), aboutWasiSdk, link = true)
        assertEquals("the field is not changed", command, page.path)
        assertFalse("an untouched page", page.isModified)
    }

    // ── files of the chosen version are gone ──────────────────────────────────

    fun testAMissingWasiSdkStaysTheChoice() {
        storage.setActiveVersion(33)
        val page = Page()

        assertEquals(listOf(NOT_USED, MISSING_33, DOWNLOAD), page.items)
        assertEquals(MISSING_33, page.selected)
        page.assertLines(foundHere(), "wasi-sdk 33.0 was chosen, but its files are missing.")
        assertFalse("an untouched page", page.isModified)

        page.path = "/typed/lldb"
        page.apply()
        assertEquals("Apply of another field keeps the choice", 33, storage.activeVersion())

        page.select(NOT_USED)
        page.apply()
        page.reset()
        assertNull(storage.activeVersion())
        assertEquals(listOf("No wasi-sdk installed", DOWNLOAD), page.items)
    }

    fun testAMissingWasiSdkWithAnLldbPath() {
        storage.setActiveVersion(33)
        settings.lldbPathInUi = "/typed/lldb"
        val page = Page()

        assertEquals(MISSING_33, page.selected)
        page.assertLines(fromPath("/typed/lldb"), "wasi-sdk 33.0 was chosen, but its files are missing.")
        assertFalse("an untouched page", page.isModified)
    }

    fun testAChoiceThatCouldNotBeReadStaysWhenOtherSettingsAreApplied() {
        installWasiSdk(33)
        storage.setActiveVersion(33)
        val manifest = storage.root.resolve("manifest.json").toFile()
        if (!manifest.setReadable(false, false) || manifest.canRead()) return
        val page = Page()
        assertTrue(manifest.setReadable(true))

        assertFalse("an untouched page", page.isModified)
        page.path = "/typed/lldb"
        page.apply()

        assertEquals("/typed/lldb", settings.lldbPathInUi)
        assertEquals(33, storage.activeVersion())
    }

    // ── download ──────────────────────────────────────────────────────────────

    fun testACancelledDownloadRestoresTheChoice() {
        installWasiSdk(33)
        installWasiSdk(35)
        storage.setActiveVersion(33)
        val fresh = Page()

        fresh.download(result = null)

        assertEquals(WASI_SDK_33, fresh.selected)
        assertFalse(fresh.isModified)

        storage.setActiveVersion(null)
        val unused = Page()
        unused.download(result = null)
        assertEquals(NOT_USED, unused.selected)
        assertFalse(unused.isModified)
    }

    fun testACancelledDownloadRestoresAMissingVersion() {
        storage.setActiveVersion(33)
        val page = Page()

        page.download(result = null)

        assertEquals(MISSING_33, page.selected)
        assertFalse(page.isModified)
    }

    fun testADownloadWithAnLldbThatStartsIsSelected() {
        installWasiSdk(33)
        storage.setActiveVersion(33)
        val page = Page()

        page.download(WasiSdkInstallResult(35, activated = true, lldbProblem = null)) {
            installWasiSdk(35)
            storage.setActiveVersion(35)
        }

        assertEquals("wasi-sdk 35.0", page.selected)
        page.assertLines("Wasm debugging will use ${storage.lldbPathForVersion(35)} from the chosen wasi-sdk 35.0.")
        assertFalse(page.isModified)
    }

    fun testADownloadWithABrokenLldbKeepsTheChoiceAndSaysWhy() {
        val lldb = installWasiSdk(33)
        storage.setActiveVersion(33)
        val used = "Wasm debugging will use $lldb from the chosen wasi-sdk 33.0."
        val broken = "wasi-sdk 35.0 was downloaded, but its LLDB does not start (exit code 137). " +
            "The choice of wasi-sdk did not change. You can choose or download another version."
        val page = Page()

        page.downloadBroken(exitCode = 137)

        assertEquals(WASI_SDK_33, page.selected)
        assertContainsElements(page.items, "wasi-sdk 35.0")
        page.assertLines(used, broken)
        assertFalse(page.isModified)

        page.select(NOT_USED)
        page.assertLines(foundHere())
        page.select(WASI_SDK_33)
        page.assertLines(used)

        page.downloadBroken(exitCode = null)
        page.assertLines(used, broken.replace(" (exit code 137)", ""))
        page.reset()
        page.assertLines(used)
    }

    fun testADownloadCancelledDuringTheCheckListsTheVersion() {
        val lldb = installWasiSdk(33)
        storage.setActiveVersion(33)
        val page = Page()

        page.download(WasiSdkInstallResult(35, activated = false, lldbProblem = null)) { installWasiSdk(35) }

        assertEquals(WASI_SDK_33, page.selected)
        assertContainsElements(page.items, "wasi-sdk 35.0")
        page.assertLines("Wasm debugging will use $lldb from the chosen wasi-sdk 33.0.")
        assertFalse(page.isModified)
    }

    fun testAMissingVersionThatIsDownloadedAgainIsSelected() {
        storage.setActiveVersion(33)
        val page = Page()

        page.download(WasiSdkInstallResult(33, false, LldbStartProblem("lldb", 137, "", null))) { installWasiSdk(33, KILLED) }

        assertEquals(WASI_SDK_33, page.selected)
        assertFalse(page.isModified)
    }

    private fun foundHere() = "Wasm debugging will use $defaultLldb, found on this computer."

    private fun fromPath(path: String) = "Wasm debugging will use $path from the LLDB path above."

    /** The settings page, opened as the settings dialog does it. */
    private inner class Page(awaitDefaultLldb: Boolean = true) {
        private val configurable = WasmRuntimeConfigurable()
        private val component: JComponent
        private var downloads = 0

        init {
            Disposer.register(testRootDisposable) { configurable.disposeUIResources() }
            component = configurable.createComponent()
            configurable.reset()
            if (awaitDefaultLldb) awaitDefaultLldb()
        }

        fun awaitDefaultLldb() =
            PlatformTestUtil.waitWithEventsDispatching("no default LLDB", { configurable.isDefaultLldbKnown }, 10)

        val isModified: Boolean get() = configurable.isModified

        fun apply() = configurable.apply()

        fun reset() = configurable.reset()

        // Looked up each time: nothing fixes that the page keeps its components.
        private val combo: ComboBox<*>
            get() = all<ComboBox<*>>().single { combo ->
                (0 until combo.itemCount).any { combo.getItemAt(it) is WasiSdkItem }
            }

        /** The items as the user reads them, versions without their folder. */
        val items: List<String> get() = (0 until combo.itemCount).map { textOf(combo.getItemAt(it)) }

        val selected: String get() = textOf(combo.selectedItem)

        fun select(item: String) {
            val combo = combo
            combo.selectedIndex = items.indexOf(item).also { check(it >= 0) { "no \"$item\" in $items" } }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }

        private fun textOf(item: Any?): String {
            @Suppress("UNCHECKED_CAST")
            val combo = combo as ComboBox<Any?>
            val component = combo.renderer.getListCellRendererComponent(JList(), item, 0, false, false)
            val text = (component as SimpleColoredComponent).getCharSequence(false).toString()
            val folder = (item as? WasiSdkItem.Installed)?.path.orEmpty()
            return text.removeSuffix(folder).trim()
        }

        private val pathField: TextFieldWithBrowseButton
            get() {
                val label = all<JLabel>().single { it.text == "LLDB path:" }
                return generateSequence(label.labelFor) { it.parent }.filterIsInstance<TextFieldWithBrowseButton>().first()
            }

        var path: String
            get() = pathField.text
            set(value) {
                pathField.text = value
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }

        val pathHint: String get() = (pathField.textField as JBTextField).emptyText.text

        val buttons: List<String?> get() = all<AbstractButton>().map { it.text }

        private val clearLink: ActionLink?
            get() = all<ActionLink>().singleOrNull { it.text == "Clear LLDB path" && isShown(it) }

        fun clearPath() {
            (clearLink ?: error("no link \"Clear LLDB path\"")).doClick()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }

        /** Chooses "Download wasi-sdk…". [install] changes the disk; without a [result] the dialog is cancelled. */
        fun download(result: WasiSdkInstallResult?, install: () -> Unit = {}) {
            val before = downloads
            configurable.showDownloadDialog = { _, onInstalled ->
                downloads++
                if (result != null) {
                    install()
                    onInstalled(result)
                }
            }
            select(DOWNLOAD)
            assertEquals("download dialogs", before + 1, downloads)
        }

        fun downloadBroken(exitCode: Int?) {
            val problem = LldbStartProblem("lldb", exitCode, "", "no reason".takeIf { exitCode == null })
            download(WasiSdkInstallResult(35, false, problem)) { installWasiSdk(35, KILLED) }
        }

        /** The visible texts of the page without markup. */
        val text: String
            get() = texts().joinToString("\n")

        private fun texts(): List<String> = all<JComponent>().filter(::isShown).mapNotNull {
            when (it) {
                is JEditorPane -> it.document.getText(0, it.document.length)
                is JLabel -> it.text?.let { text -> if (text.startsWith("<html>")) plain(text) else text }
                else -> null
            }
        }.map { it.replace("\u200B", "").replace(Regex("[\\s\\u00A0]+"), " ").trim() }

        private fun plain(html: String): String = StringUtil.unescapeXmlEntities(StringUtil.removeHtmlTags(html))

        /** Exactly these lines are shown, in this order, whether as one text or as several. */
        fun assertLines(vararg lines: String, link: Boolean = false) {
            val shown = texts().joinToString(" ")
            val all = lines.joinToString(" ")
            assertTrue("expected:\n$all\non the page:\n$text", all in shown)
            val rest = shown.replaceFirst(all, "")
            for (start in LINE_PARTS) assertFalse("unexpected \"$start\" on the page:\n$text", start in rest)
            assertEquals("link \"Clear LLDB path\"", link, clearLink != null)
        }

        private inline fun <reified T : Component> all(): List<T> =
            UIUtil.uiTraverser(component).filter(T::class.java).toList()

        /** Not `isShowing`: the page has no window here. */
        private fun isShown(shown: Component): Boolean =
            generateSequence(shown) { if (it === component) null else it.parent }.all { it.isVisible }
    }

    private companion object {
        const val NOT_USED = "Do not use a wasi-sdk"
        const val WASI_SDK_33 = "wasi-sdk 33.0"
        const val MISSING_33 = "wasi-sdk 33.0 (files are missing)"
        const val DOWNLOAD = "Download wasi-sdk…"

        /** A part of each line that can stand below the LLDB path. */
        val LINE_PARTS = listOf(
            "Wasm debugging will use", ", found on this computer", "No LLDB was found", "is not used because",
            "This is the LLDB of the chosen", "but its files are missing", "but its LLDB does not start",
        )
    }
}
