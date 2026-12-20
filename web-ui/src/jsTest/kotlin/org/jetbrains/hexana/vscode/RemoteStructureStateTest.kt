package org.jetbrains.hexana.vscode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.await
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.providers.StructureRange
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The fixed Sections tab, the structure-failed state and the empty strip of a remote document.
 *
 * - `format.structureTab` decides the fixed Sections tab: true for core Wasm and component, false for native files,
 *   which get `Sections` only from their provider, so never two.
 * - A parse failure is shown once: in the Sections body with the fixed tab, else in the panel body. Placeholders that
 *   fail with `parseFailed` are removed.
 * - An empty strip hides the panel, except while a structure failure has to be shown.
 * - The overlay and the partial-load note stay off while `hexana/structure` is in flight and after it fails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteStructureStateTest {
    private val fake = FakeRemoteClient()
    private val gates = Gates()
    private val logs = mutableListOf<String>()

    private fun live(structureTab: Boolean, name: String = if (structureTab) "app.wasm" else "app.elf") = RemoteScreen.Live(
        fileName = name,
        filePath = "/work/$name",
        fileSize = 1L shl 20,
        formatLabel = if (structureTab) "WebAssembly" else "ELF 64-bit",
        structureTab = structureTab,
    )

    /** Structure, tabs and every tab wait on [gates] under the keys `structure`, `tabs` and the placeholder id. */
    private fun TestScope.model(structureTab: Boolean): RemoteEditorModel {
        fake.handlers[RemoteMethods.STRUCTURE] = { gates.call("structure") }
        fake.handlers[RemoteMethods.TABS] = { gates.call("tabs") }
        fake.handlers[RemoteMethods.TAB] = { params -> gates.call(params.str("placeholderId")) }
        return RemoteEditorModel(fake, backgroundScope, live(structureTab), log = { logs += it })
    }

    private val exports = placeholder("1:Exports", "Exports", providerIndex = 1, indexInProvider = 0)
    private val imports = placeholder("1:Imports", "Imports", providerIndex = 1, indexInProvider = 1)
    private val native = placeholder("3:*", "", kind = "provider", providerIndex = 3)
    private val structure = structureResult(null, "structures", Triple(0L, 8L, "Header"), Triple(8L, 64L, "Type"))

    private fun RemoteEditorModel.ids() = tabs.strip.map { it.id }
    private fun RemoteEditorModel.tabTitles() = tabs.strip.filter { !it.isStatusItem }.map { it.title }

    private fun assertOverlayOff(model: RemoteEditorModel) {
        assertFalse(model.overlayEnabled, "the structure overlay stays off")
        assertFalse(model.showPartialLoadNote, "no partial-load note without a prefix answer")
        assertTrue(model.structureRanges.isEmpty())
    }

    // ---------------------------------------------------------------- structureTab = true

    @Test
    fun withTheStructureTabSectionsIsFirstAndPreparingUntilTheAnswer() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(exports, imports))
        runCurrent()

        assertEquals(listOf(REMOTE_SECTIONS_TAB, "1:Exports", "1:Imports"), model.ids())
        assertEquals(REMOTE_SECTIONS_TAB, model.tabs.selectedId)
        assertEquals("Preparing Sections…", model.sectionsBody)
        assertOverlayOff(model)

        gates.answer("structure", structure)
        runCurrent()

        assertNull(model.sectionsBody)
        assertEquals(listOf(StructureRange(0, 8, "Header"), StructureRange(8, 64, "Type")), model.structureRanges)
        assertTrue(model.overlayEnabled)
        assertFalse(model.showPartialLoadNote, "whole coverage")
        assertEquals(ParseCoverage.WholeFile, model.coverageOverride)
    }

    @Test
    fun onlyAPrefixAnswerShowsThePartialLoadNote() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()

        gates.answer("structure", structureResult(4096L, "symbols"))
        runCurrent()

        assertTrue(model.showPartialLoadNote)
    }

    @Test
    fun aStructureErrorIsShownInTheSectionsBodyAndRetryReSendsStructure() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(exports))
        gates.fail("structure", "parseFailed", "bad magic")
        runCurrent()

        assertEquals("Could not read the structure of this file: bad magic.", model.sectionsBody)
        assertEquals("Could not read the structure of this file: bad magic.", model.structureMessage)
        assertOverlayOff(model)

        model.retryStructure()
        runCurrent()
        assertEquals(2, fake.methods().count { it == RemoteMethods.STRUCTURE })
        assertEquals("Preparing Sections…", model.sectionsBody, "back to its preparing state")

        gates.answer("structure", structure)
        runCurrent()
        assertNull(model.sectionsBody)
        assertNull(model.structureMessage)
    }

    @Test
    fun anyStructureErrorIsTheStructureFailedState() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()

        gates.fail("structure", "ioError", "read failed")
        runCurrent()

        assertEquals("Could not read the structure of this file: read failed.", model.sectionsBody)
    }

    @Test
    fun retryAfterAParseFailureAlsoReRequestsTheTabsAndTheRemovedPlaceholders() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(exports, imports))
        runCurrent()
        gates.fail("structure", "parseFailed", "bad module")
        gates.fail("1:Exports", "parseFailed", "bad module")
        gates.answer("1:Imports", tabResult(tabInfo("1:Imports", "Imports", providerIndex = 1, indexInProvider = 1)))
        runCurrent()

        assertEquals(listOf(REMOTE_SECTIONS_TAB, "1:Imports"), model.ids(), "Exports removed, no per-tab error")
        assertTrue(model.tabs.strip.none { it.status == RemoteTabStatus.Failed })

        model.retryStructure()
        runCurrent()
        gates.answer("structure", structure)
        runCurrent()

        val after = fake.methods()
        val structureAgain = after.lastIndexOf(RemoteMethods.STRUCTURE)
        val exportsAgain = fake.requests.indexOfLast {
            it.first == RemoteMethods.TAB && it.second.str("placeholderId") == "1:Exports"
        }
        assertTrue(structureAgain < exportsAgain, "structure first, then the removed placeholder: $after")
        assertEquals(1, fake.tabRequests().count { it == "1:Imports" }, "a resolved tab is not asked again")
        assertEquals(1, after.count { it == RemoteMethods.TABS }, "the tabs list did not fail, so it is not asked again")
        assertEquals("Preparing Exports…", model.tabs.strip.first { it.id == "1:Exports" }.bodyText)
    }

    @Test
    fun retryReSendsTheTabsListWhenItFailedWithTheParseError() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()
        gates.fail("structure", "parseFailed", "bad module")
        gates.fail("tabs", "parseFailed", "bad module")
        runCurrent()

        assertEquals(listOf(REMOTE_SECTIONS_TAB), model.ids(), "no Tabs-unavailable item for a parse failure")

        model.retryStructure()
        runCurrent()
        gates.answer("structure", structure)
        runCurrent()

        val methods = fake.methods()
        assertEquals(2, methods.count { it == RemoteMethods.TABS })
        assertTrue(methods.lastIndexOf(RemoteMethods.STRUCTURE) < methods.lastIndexOf(RemoteMethods.TABS), "$methods")
    }

    // ---------------------------------------------------------------- structureTab = false

    @Test
    fun withoutTheStructureTabThereIsNoFixedTabAndAnElfShowsOneSections() = runTest {
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        assertTrue(model.tabs.strip.none { it.id == REMOTE_SECTIONS_TAB }, "no fixed tab")
        assertTrue(RemoteMethods.STRUCTURE in fake.methods(), "structure still feeds the overlay")

        gates.answer("tabs", tabsResult(native))
        runCurrent()
        gates.answer(
            "3:*",
            tabResult(
                tabInfo("3:Sections", "Sections", providerIndex = 3, indexInProvider = 0),
                tabInfo("3:Segments", "Segments", providerIndex = 3, indexInProvider = 1),
                tabInfo("3:Symbols", "Symbols", providerIndex = 3, indexInProvider = 2),
            ),
        )
        gates.answer("structure", structure)
        runCurrent()

        assertEquals(listOf("Sections", "Segments", "Symbols"), model.tabTitles())
        assertEquals(1, model.tabTitles().count { it == "Sections" }, "exactly one Sections")
        assertEquals("3:Sections", model.tabs.selectedId)
        assertTrue(model.overlayEnabled)
    }

    @Test
    fun withoutTheStructureTabTheStructureMessageShowsInThePanelBodyWhenNothingIsSelected() = runTest {
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(native))
        runCurrent()

        gates.fail("structure", "parseFailed", "bad header")
        gates.fail("3:*", "parseFailed", "bad header")
        runCurrent()

        assertTrue(model.tabs.strip.isEmpty(), "the provider item is removed, not marked failed")
        assertNull(model.sectionsBody, "no fixed tab to carry it")
        assertEquals("Could not read the structure of this file: bad header.", model.panelBody)
        assertTrue(model.panelVisible, "a structure failure keeps the panel")
        assertOverlayOff(model)
    }

    @Test
    fun theParseErrorIsShownOnceWhenEveryPlaceholderIsRemoved() = runTest {
        // structureTab = false, parseFailed, every placeholder removed: the panel still shows the
        // structure message with Retry.
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(exports, imports, native))
        runCurrent()
        gates.fail("structure", "parseFailed", "cut inside code")
        gates.fail("1:Exports", "parseFailed", "cut inside code")
        gates.fail("1:Imports", "parseFailed", "cut inside code")
        gates.fail("3:*", "parseFailed", "cut inside code")
        runCurrent()

        assertTrue(model.tabs.strip.isEmpty())
        assertTrue(model.panelVisible)
        assertEquals("Could not read the structure of this file: cut inside code.", model.panelBody)
        assertTrue(model.panelBodyHasRetry)

        model.retryStructure()
        runCurrent()
        assertEquals(2, fake.methods().count { it == RemoteMethods.STRUCTURE })
        gates.answer("structure", structure)
        runCurrent()
        assertEquals(
            setOf("1:Exports", "1:Imports", "3:*"),
            fake.tabRequests().drop(3).toSet(),
            "every placeholder removed for the parse error is asked again",
        )
    }

    @Test
    fun aFailingTabsListWithTabFailedShowsTheRetryLink() = runTest {
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("structure", structure)
        gates.fail("tabs", "tabFailed", "probe broke")
        runCurrent()

        val item = model.tabs.strip.single()
        assertTrue(item.isStatusItem)
        assertEquals("⚠ Tabs unavailable · Retry", item.title)
        assertEquals("Could not prepare the tabs for this file: probe broke.", model.panelBody)
        assertTrue(model.panelVisible)
    }

    // ---------------------------------------------------------------- empty strip

    @Test
    fun zeroPlaceholdersWithoutTheStructureTabHidesThePanel() = runTest {
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("structure", structure)
        gates.answer("tabs", tabsResult())
        runCurrent()

        assertTrue(model.tabs.strip.isEmpty())
        assertFalse(model.panelVisible, "hidden, as HexanaPanel hides an empty tab list")
    }

    @Test
    fun everyPlaceholderResolvingToNothingHidesThePanel() = runTest {
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("structure", structure)
        gates.answer("tabs", tabsResult(native))
        runCurrent()
        assertTrue(model.panelVisible, "the Preparing tabs item is shown first")

        gates.answer("3:*", tabResult())
        runCurrent()

        assertFalse(model.panelVisible)
    }

    @Test
    fun theStructureTabKeepsThePanelEvenWithZeroPlaceholders() = runTest {
        val model = model(structureTab = true)
        model.start()
        runCurrent()
        gates.answer("structure", structure)
        gates.answer("tabs", tabsResult())
        runCurrent()

        assertEquals(listOf(REMOTE_SECTIONS_TAB), model.ids())
        assertTrue(model.panelVisible)
    }

    @Test
    fun hidingThePanelKeepsTheHexViewWhereItWas() = runTest {
        // The hex view keeps its scroll offset and focus when the panel hides. At model level: the
        // hex bytes are the same instance with no refetch, the start offset is unchanged and no tab takes focus.
        val start = RemoteScreen.Live(
            fileName = "rand.bin",
            filePath = "/work/rand.bin",
            fileSize = 1L shl 20,
            formatLabel = "Binary",
            hexTopOffset = 0x4000,
            structureTab = false,
        )
        fake.handlers[RemoteMethods.STRUCTURE] = { gates.call("structure") }
        fake.handlers[RemoteMethods.TABS] = { gates.call("tabs") }
        fake.handlers[RemoteMethods.TAB] = { params -> gates.call(params.str("placeholderId")) }
        val model = RemoteEditorModel(fake, backgroundScope, start, log = { logs += it })
        model.start()
        runCurrent()
        val bytes = model.hexBytes
        bytes.prefetch(0x4000, 0x5000)
        Promise.resolve(Unit).await()
        val readsBefore = fake.reads.toList()

        gates.answer("structure", structure)
        gates.answer("tabs", tabsResult(native))
        runCurrent()
        gates.answer("3:*", tabResult())
        runCurrent()

        assertFalse(model.panelVisible)
        assertSame(bytes, model.hexBytes)
        assertEquals(0x4000L, model.initialHexTop)
        assertEquals(0x4000.toByte(), model.hexBytes.byteOrNull(0x4000))
        assertEquals(readsBefore, fake.reads, "no page is fetched again")
        assertNull(model.tabs.selectedId, "nothing in the hidden panel holds the selection or the focus")
    }

    // ---------------------------------------------------------------- native: tabs fine, structure failed

    @Test
    fun aNativeStructureFailureWithResolvedTabsIsLoggedAndAddsNoUi() = runTest {
        // Tabs resolve but hexana/structure fails on a native file: log it, add no UI.
        val model = model(structureTab = false)
        model.start()
        runCurrent()
        gates.answer("tabs", tabsResult(native))
        runCurrent()
        gates.answer("3:*", tabResult(tabInfo("3:Sections", "Sections", providerIndex = 3)))
        gates.fail("structure", "ioError", "overlay broke")
        runCurrent()

        assertEquals("3:Sections", model.tabs.selectedId)
        assertNull(model.panelBody, "a selected tab shows its own body")
        assertEquals(listOf("Sections"), model.tabTitles(), "no extra tab or item")
        assertOverlayOff(model)
        assertTrue(logs.any { "overlay broke" in it }, "the failure is logged: $logs")
    }

    @Test
    fun waitingForTheStructureLeavesTheOverlayAndNoteOff() = runTest {
        val never = CompletableDeferred<JsonElement>()
        fake.handlers[RemoteMethods.STRUCTURE] = { never.await() }
        fake.handlers[RemoteMethods.TABS] = { never.await() }
        val model = RemoteEditorModel(fake, backgroundScope, live(structureTab = false), log = { logs += it })
        model.start()
        runCurrent()

        assertOverlayOff(model)
        assertNull(model.structureMessage)
    }
}
