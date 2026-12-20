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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What `RemoteEditorContent` is built from: a hex view that works before any tab answers, reads only the pages on
 * screen, shows the server's format label, takes its tabs from the server and cannot edit.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteEditorContentTest {
    private val fake = FakeRemoteClient()
    private val fileSize = 3L * 1024 * 1024 * 1024
    private val page = PagedHexBytes.PAGE_SIZE.toLong()
    private val never = CompletableDeferred<JsonElement>()

    // A core Wasm file, so the fixed Sections tab exists (format.structureTab); RemoteStructureStateTest covers false.
    private fun live(size: Long = fileSize, restoreTabId: String? = null, top: Long = 0) = RemoteScreen.Live(
        fileName = "app.wasm",
        filePath = "/work/app.wasm",
        fileSize = size,
        formatLabel = "WebAssembly",
        restoreTabId = restoreTabId,
        hexTopOffset = top,
        structureTab = true,
    )

    /** The server answers nothing to structure, tabs or tabs' resolution until a test says so. */
    private fun TestScope.silentModel(live: RemoteScreen.Live = live()): RemoteEditorModel {
        fake.handlers[RemoteMethods.STRUCTURE] = { never.await() }
        fake.handlers[RemoteMethods.TABS] = { never.await() }
        fake.handlers[RemoteMethods.TAB] = { never.await() }
        return RemoteEditorModel(fake, backgroundScope, live)
    }

    @Test
    fun theHexViewHasTheFullSizeAndNeedsNoTabAnswer() = runTest {
        val model = silentModel()
        model.start()
        runCurrent()

        assertEquals(fileSize, model.hexBytes.size)
        assertFalse(model.hexBytes.isFullyLoaded)
        assertNull(model.hexBytes.byteOrNull(0), "not fetched yet")
        Promise.resolve(Unit).await()
        assertEquals(0.toByte(), model.hexBytes.byteOrNull(0))
        assertEquals(0x7F.toByte(), model.hexBytes.byteOrNull(0x7F))
    }

    @Test
    fun theHexViewReadsBeforeStructureOrTabsAnswer() = runTest {
        val model = silentModel()
        model.start()
        runCurrent()
        // Both requests are out and unanswered; the hex bytes arrive regardless.
        assertEquals(setOf(RemoteMethods.STRUCTURE, RemoteMethods.TABS), fake.methods().toSet())

        model.hexBytes.byteOrNull(100)
        Promise.resolve(Unit).await()

        assertEquals(100.toByte(), model.hexBytes.byteOrNull(100))
        assertEquals(RemoteTabStatus.Resolved, model.tabs.strip.single().status)
        assertEquals("Preparing Sections…", model.sectionsBody)
    }

    @Test
    fun onlyThePagesOnScreenAndTheirNeighboursAreFetched() = runTest {
        val model = silentModel()
        model.start()
        runCurrent()

        model.hexBytes.prefetch(0, 4096)
        Promise.resolve(Unit).await()

        assertTrue(fake.reads.isNotEmpty())
        assertTrue(fake.reads.all { (offset, length) -> offset <= page && length.toLong() <= page }, "reads: ${fake.reads}")
        assertTrue(fake.reads.any { it.first == 0L })
    }

    @Test
    fun aViewFarIntoTheFileFetchesOnlyThatPlace() = runTest {
        val model = silentModel()
        val far = 2_684_354_560L // 2.5 GiB
        model.hexBytes.prefetch(far, far + 4096)
        Promise.resolve(Unit).await()

        assertTrue(fake.reads.isNotEmpty())
        assertTrue(fake.reads.all { (offset, _) -> offset in (far - page)..(far + 2 * page) }, "reads: ${fake.reads}")
        assertEquals(far.toByte(), model.hexBytes.byteOrNull(far))
    }

    @Test
    fun theFormatLabelComesFromTheOpenResult() = runTest {
        assertEquals("WebAssembly", silentModel().fileTypeLabelOverride)
    }

    @Test
    fun noTabsComeFromTheLocalRegistry() = runTest {
        val model = silentModel()
        assertFalse(model.includeProviderTabs)
        model.start()
        runCurrent()

        assertTrue(
            fake.methods().all { it in setOf(RemoteMethods.STRUCTURE, RemoteMethods.TABS, RemoteMethods.TAB, RemoteMethods.TABLE_ROWS) },
            "only the relayed requests: ${fake.methods()}",
        )
    }

    @Test
    fun theViewIsReadOnlyAndPartial() = runTest {
        val model = silentModel()
        assertTrue(model.isReadOnly)
        assertEquals(fileSize, model.partialFileSize)
    }

    @Test
    fun theHexViewStartsWhereTheScreenSays() = runTest {
        assertEquals(0L, silentModel().initialHexTop)
        assertEquals(0x1000L, silentModel(live(top = 0x1000)).initialHexTop)
    }

    @Test
    fun anEmptyFileHasAnEmptyHexView() = runTest {
        val model = silentModel(live(size = 0))
        assertEquals(0L, model.hexBytes.size)
        assertNull(model.hexBytes.byteOrNull(0))
        assertEquals(emptyList(), fake.reads)
    }

    @Test
    fun sectionsIsTheFixedFirstTabAndItsBodyIsPreparingUntilStructureAnswers() = runTest {
        val model = silentModel()
        model.start()
        runCurrent()

        assertEquals(listOf("Sections"), model.tabs.strip.map { it.id })
        assertEquals("Preparing Sections…", model.sectionsBody)
        assertTrue(model.structureRanges.isEmpty())
        val before = assertIs<ParseCoverage.Prefix>(model.coverageOverride)
        assertEquals("structures", before.missing)
    }

    @Test
    fun theStructureAnswerFillsTheRangesAndEndsThePreparingBody() = runTest {
        val model = silentModel()
        fake.handlers[RemoteMethods.STRUCTURE] = {
            structureResult(null, "structures", Triple(0L, 64L, "ELF header"), Triple(2_800_000_000L, 4_096L, ".symtab"))
        }
        model.start()
        runCurrent()

        assertNull(model.sectionsBody)
        assertEquals(
            listOf(StructureRange(0, 64, "ELF header"), StructureRange(2_800_000_000L, 4_096, ".symtab")),
            model.structureRanges,
        )
        assertEquals(ParseCoverage.WholeFile, model.coverageOverride)
    }

    @Test
    fun aPrefixCoverageIsKept() = runTest {
        val model = silentModel()
        fake.handlers[RemoteMethods.STRUCTURE] = { structureResult(1_000_000L, "symbols") }
        model.start()
        runCurrent()

        assertEquals(ParseCoverage.Prefix(1_000_000L, "symbols"), model.coverageOverride)
    }

    @Test
    fun theRestoredTabIsPassedToTheStrip() = runTest {
        val model = silentModel(live(restoreTabId = "0:Symbols"))
        fake.handlers[RemoteMethods.TABS] = {
            tabsResult(placeholder("0:Headers", "Headers"), placeholder("0:Symbols", "Symbols", indexInProvider = 1))
        }
        model.start()
        runCurrent()

        assertEquals("0:Symbols", model.tabs.selectedId)
        assertNotNull(model.tabs.strip.firstOrNull { it.id == "Sections" })
    }

    @Test
    fun searchGoesToTheServer() = runTest {
        val model = silentModel()
        val at = model.onSearchFile(byteArrayOf(0x7F, 0x45), 10L, reverse = true).await()

        assertEquals(1234L, at)
        assertEquals(listOf(Triple(listOf<Byte>(0x7F, 0x45), 10L, true)), fake.searches)
    }
}
