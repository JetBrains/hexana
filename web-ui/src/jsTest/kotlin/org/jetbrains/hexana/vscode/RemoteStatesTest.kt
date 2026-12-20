package org.jetbrains.hexana.vscode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** What the editor area of a remote document shows for each message the host sends, and what its buttons post. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteStatesTest {
    private val posted = mutableListOf<String>()
    private val fileSize = 3L * 1024 * 1024 * 1024

    private fun TestScope.state() = RemoteEditorState(backgroundScope, post = { posted += it })

    private fun loaded(size: Long = fileSize, name: String = "app.elf") =
        RemoteHostEvent.Loaded(name, "/work/$name", RemoteOpenResult(size, "ELF 64-bit"))

    private fun RemoteEditorState.live(): RemoteScreen.Live = assertIs<RemoteScreen.Live>(screen)

    private fun RemoteEditorState.status(): RemoteScreen.Status = assertIs<RemoteScreen.Status>(screen)

    private fun RemoteEditorState.loading(): RemoteScreen.Loading = assertIs<RemoteScreen.Loading>(screen)

    @Test
    fun nothingIsShownBeforeTheFirstMessage() = runTest {
        assertEquals(RemoteScreen.Idle, state().screen)
    }

    @Test
    fun startingShowsTheServerIsStarting() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("starting", "app.elf"))
        assertEquals(RemoteScreen.Loading("Starting the Hexana language server…"), state.screen)
    }

    @Test
    fun openingNamesTheFile() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("starting", "app.elf"))
        state.onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        assertEquals(RemoteScreen.Loading("Opening app.elf…"), state.screen)
    }

    @Test
    fun aSlowOpenAddsTheMutedLineAfterTenSeconds() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        runCurrent()

        advanceTimeBy(9_999)
        assertNull(state.loading().slowText)
        advanceTimeBy(2)
        runCurrent()

        val loading = state.loading()
        assertEquals("Opening app.elf…", loading.text)
        assertEquals("This is taking longer than usual. Close the editor to cancel.", loading.slowText)
    }

    @Test
    fun anOpenThatFinishesInTimeNeverShowsTheSlowLine() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        advanceTimeBy(5_000)
        state.onEvent(loaded())
        advanceTimeBy(60_000)
        runCurrent()

        assertIs<RemoteScreen.Live>(state.screen)
    }

    @Test
    fun loadedShowsTheLiveEditorWithTheOpenResult() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        state.onEvent(loaded())

        val live = state.live()
        assertEquals("app.elf", live.fileName)
        assertEquals("/work/app.elf", live.filePath)
        assertEquals(fileSize, live.fileSize)
        assertEquals("ELF 64-bit", live.formatLabel)
        assertNull(live.infoBar)
        assertNull(live.restoreTabId)
        assertEquals(0L, live.hexTopOffset)
    }

    // ---- server stopped ------------------------------------------------------------------------

    @Test
    fun aRestartingServerShowsReopening() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        assertEquals(RemoteScreen.Loading("The Hexana language server stopped. Reopening…"), state.screen)
    }

    @Test
    fun aCrashLoopShowsTheTerminalMessageWithThreeActions() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.ServerStopped(final = true))

        val status = state.status()
        assertEquals("The Hexana language server stopped after repeated crashes.", status.text)
        assertEquals(
            listOf(RemoteAction.OpenInBuiltInViewer, RemoteAction.Restart, RemoteAction.ShowLog),
            status.actions,
        )
        assertEquals(listOf("Open in Built-in Viewer", "Restart", "Show Log"), status.actions.map { it.label })
    }

    @Test
    fun eachTerminalActionPostsItsOwnMessageOnce() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.ServerStopped(final = true))

        state.perform(RemoteAction.OpenInBuiltInViewer)
        assertEquals(listOf("remote-open-builtin"), posted)
        state.perform(RemoteAction.Restart)
        assertEquals(listOf("remote-open-builtin", "remote-restart-server"), posted)
        state.perform(RemoteAction.ShowLog)
        assertEquals(listOf("remote-open-builtin", "remote-restart-server", "remote-show-log"), posted)
    }

    @Test
    fun retryPostsRetryOpen() = runTest {
        val state = state()
        state.perform(RemoteAction.Retry)
        assertEquals(listOf("remote-retry-open"), posted)
    }

    @Test
    fun aRestartedServerReturnsToTheLiveEditor() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.ServerStopped(final = true))
        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        state.onEvent(loaded())

        assertIs<RemoteScreen.Live>(state.screen)
    }

    // ---- open failed ---------------------------------------------------------------------------

    private fun RemoteEditorState.failedWith(kind: String, message: String): RemoteScreen.Status {
        onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        onEvent(RemoteHostEvent.OpenFailed(kind, message))
        return status()
    }

    @Test
    fun anIoErrorShowsTheServersMessage() = runTest {
        val status = state().failedWith("ioError", "Permission denied")
        assertEquals("Could not open app.elf on the Hexana language server: Permission denied.", status.text)
    }

    @Test
    fun aVanishedFileHasItsOwnMessage() = runTest {
        val status = state().failedWith("fileGone", "ENOENT: whatever the server said")
        assertEquals("Could not open app.elf on the Hexana language server: the file no longer exists.", status.text)
    }

    @Test
    fun aTooLargeFileShowsTheServersMessage() = runTest {
        val status = state().failedWith("tooLarge", "the file is larger than the server can map")
        assertEquals(
            "Could not open app.elf on the Hexana language server: the file is larger than the server can map.",
            status.text,
        )
    }

    @Test
    fun anyOtherFailureIsAnInternalError() = runTest {
        val status = state().failedWith("internalError", "java.lang.IllegalStateException at X.kt:12")
        assertEquals("Could not open app.elf on the Hexana language server: internal error, see the log.", status.text)
        assertEquals(
            "Could not open app.elf on the Hexana language server: internal error, see the log.",
            state().failedWith("somethingNew", "x").text,
        )
    }

    @Test
    fun anOpenFailureOffersRetryBuiltInViewerAndTheLog() = runTest {
        val status = state().failedWith("ioError", "Permission denied")
        assertEquals(
            listOf(RemoteAction.Retry, RemoteAction.OpenInBuiltInViewer, RemoteAction.ShowLog),
            status.actions,
        )
        assertEquals(listOf("Retry", "Open in Built-in Viewer", "Show Log"), status.actions.map { it.label })
    }

    @Test
    fun anOpenFailureNamesTheFileOfTheLastStatus() = runTest {
        val state = state()
        state.onEvent(RemoteHostEvent.Status("opening", "other.bin"))
        state.onEvent(RemoteHostEvent.OpenFailed("ioError", "Permission denied"))
        assertEquals("Could not open other.bin on the Hexana language server: Permission denied.", state.status().text)
    }

    @Test
    fun afterARetryTheEditorOpensAgain() = runTest {
        val state = state()
        state.failedWith("ioError", "Permission denied")
        state.onEvent(RemoteHostEvent.Status("opening", "app.elf"))
        assertEquals(RemoteScreen.Loading("Opening app.elf…"), state.screen)
        state.onEvent(loaded())
        assertIs<RemoteScreen.Live>(state.screen)
    }

    // ---- document changed ----------------------------------------------------------------------

    @Test
    fun aModifiedFileShowsTheInfoBarOverTheLiveEditor() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))

        val live = state.live()
        assertEquals("The file changed on disk. Reopening…", live.infoBar)
        assertEquals("app.elf", live.fileName)
    }

    @Test
    fun aTruncatedFileShowsTheSameBar() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.DocumentChanged("truncated"))
        assertEquals("The file changed on disk. Reopening…", state.live().infoBar)
    }

    @Test
    fun theBarGoesWhenTheReopenedDocumentArrives() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))
        state.onEvent(loaded())
        assertNull(state.live().infoBar)
    }

    @Test
    fun aDeletedFileShowsAMessageWithoutActions() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.DocumentChanged("deleted"))

        assertEquals(RemoteScreen.Status("The file was deleted.", emptyList()), state.screen)
    }

    // ---- built-in viewer -----------------------------------------------------------------------

    @Test
    fun loadWasmAfterRemoteModeShowsTheBuiltInViewer() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onEvent(RemoteHostEvent.ServerStopped(final = true))
        state.onBuiltInLoaded()
        assertEquals(RemoteScreen.BuiltIn, state.screen)
    }

    // ---- the place is kept across a reopening ---------------------------------------------------

    @Test
    fun theHexOffsetIsKeptWhenTheNewFileStillContainsIt() = runTest {
        val state = state()
        state.onEvent(loaded(size = 0x10000))
        state.onHexTopOffset(0x1000)
        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))
        state.onEvent(loaded(size = 0x10000))

        assertEquals(0x1000L, state.live().hexTopOffset)
    }

    @Test
    fun theHexOffsetIsKeptWhenTheFileGrew() = runTest {
        val state = state()
        state.onEvent(loaded(size = 0x2000))
        state.onHexTopOffset(0x1000)
        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))
        state.onEvent(loaded(size = 0x4000))

        assertEquals(0x1000L, state.live().hexTopOffset)
    }

    @Test
    fun theHexOffsetFallsBackToTheTopWhenTheNewFileEndsBeforeIt() = runTest {
        val state = state()
        state.onEvent(loaded(size = 0x10000))
        state.onHexTopOffset(0x8000)
        state.onEvent(RemoteHostEvent.DocumentChanged("truncated"))
        state.onEvent(loaded(size = 0x1000))

        assertEquals(0L, state.live().hexTopOffset)
    }

    @Test
    fun anOffsetAtTheNewEndIsOutsideTheFile() = runTest {
        val state = state()
        state.onEvent(loaded(size = 0x10000))
        state.onHexTopOffset(0x1000)
        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))
        state.onEvent(loaded(size = 0x1000))

        assertEquals(0L, state.live().hexTopOffset)
    }

    @Test
    fun anOffsetPastTwoGibIsKeptAcrossARestart() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onHexTopOffset(2_684_354_560L)
        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        state.onEvent(loaded())

        assertEquals(2_684_354_560L, state.live().hexTopOffset)
    }

    @Test
    fun theSelectedTabIsRestoredByIdAfterAReopening() = runTest {
        val state = state()
        state.onEvent(loaded())
        assertNull(state.live().restoreTabId)
        state.onTabSelected("0:Symbols")

        state.onEvent(RemoteHostEvent.DocumentChanged("modified"))
        state.onEvent(loaded())
        assertEquals("0:Symbols", state.live().restoreTabId)

        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        state.onEvent(loaded())
        assertEquals("0:Symbols", state.live().restoreTabId)
    }

    @Test
    fun theLatestTabAndOffsetWin() = runTest {
        val state = state()
        state.onEvent(loaded())
        state.onTabSelected("0:Headers")
        state.onTabSelected("1:Strings")
        state.onHexTopOffset(0x10)
        state.onHexTopOffset(0x20)
        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        state.onEvent(loaded())

        assertEquals("1:Strings", state.live().restoreTabId)
        assertEquals(0x20L, state.live().hexTopOffset)
    }

    @Test
    fun aRestoredTabIsPassedToTheNewTabModel() = runTest {
        // The state's restoreTabId is what RemoteEditorModel hands to RemoteTabsModel.
        val state = state()
        state.onEvent(loaded())
        state.onTabSelected("0:Symbols")
        state.onEvent(RemoteHostEvent.ServerStopped(final = false))
        state.onEvent(loaded())

        val fake = FakeRemoteClient()
        fake.handlers[RemoteMethods.TABS] = { tabsResult(placeholder("0:Headers", "Headers"), placeholder("0:Symbols", "Symbols")) }
        fake.handlers[RemoteMethods.STRUCTURE] = { structureResult() }
        fake.handlers[RemoteMethods.TAB] = { Gates().call(it.str("placeholderId")) }
        val model = RemoteEditorModel(fake, backgroundScope, state.live())
        model.start()
        runCurrent()

        assertEquals("0:Symbols", model.tabs.selectedId)
    }
}
