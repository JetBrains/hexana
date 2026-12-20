package org.jetbrains.hexana.vscode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tab strip of a remote document: placeholders from `hexana/tabs`, each resolved by its own `hexana/tab`. A named
 * placeholder is a tab from the start; a `provider` placeholder is a status item in the strip (`Preparing tabs…`, then
 * `⚠ Tabs unavailable · Retry` on failure) that its tabs replace. A `remainder` placeholder is never drawn; its tabs,
 * if any, are inserted at their order key. A tab that is slow, absent or broken changes only its own entry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteTabPlaceholderTest {
    private val fake = FakeRemoteClient()
    private val gates = Gates()

    private fun TestScope.model(leading: List<String> = emptyList(), restore: String? = null): RemoteTabsModel {
        fake.handlers[RemoteMethods.TAB] = { params -> gates.call(params.str("placeholderId")) }
        return RemoteTabsModel(fake, backgroundScope, leading, restore)
    }

    private fun answerTabs(vararg placeholders: JsonObject) {
        fake.handlers[RemoteMethods.TABS] = { tabsResult(*placeholders) }
    }

    private val headers = placeholder("0:Headers", "Headers", priority = "High", providerIndex = 0, indexInProvider = 0)
    private val symbols = placeholder("0:Symbols", "Symbols", priority = "High", providerIndex = 0, indexInProvider = 1)
    private val strings = placeholder("1:Strings", "Strings", priority = "Low", providerIndex = 1, indexInProvider = 0)
    private val native = placeholder("2:*", "", kind = "provider", providerIndex = 2)

    private fun RemoteTabsModel.ids() = strip.map { it.id }
    private fun RemoteTabsModel.item(id: String) = strip.first { it.id == id }

    // ---------------------------------------------------------------- named placeholders

    @Test
    fun placeholdersAppearInStripOrderWithPreparingBodies() = runTest {
        answerTabs(strings, symbols, headers)
        val model = model()
        model.start()
        runCurrent()

        assertEquals(listOf("0:Headers", "0:Symbols", "1:Strings"), model.ids())
        assertEquals(listOf("Headers", "Symbols", "Strings"), model.strip.map { it.title })
        assertEquals(
            listOf("Preparing Headers…", "Preparing Symbols…", "Preparing Strings…"),
            model.strip.map { it.bodyText },
        )
        assertTrue(model.strip.all { it.status == RemoteTabStatus.Resolving })
        assertTrue(model.strip.none { it.isStatusItem }, "named placeholders are tabs, not status items")
    }

    @Test
    fun theTabsRequestHasNoParametersAndEachTabIsRequestedByPlaceholderId() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()

        assertEquals(RemoteMethods.TABS, fake.methods().first())
        assertEquals(emptyMap(), fake.requests.first().second)
        assertEquals(setOf("0:Headers", "0:Symbols", "1:Strings"), fake.tabRequests().toSet())
    }

    @Test
    fun aSlowTabDoesNotHoldBackTheOthers() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()
        assertEquals(3, fake.tabRequests().size, "every tab is requested before any answer")

        gates.answer("0:Headers", tabResult(tabInfo("0:Headers", "Headers", rowCount = 3)))
        gates.answer("1:Strings", tabResult(tabInfo("1:Strings", "Strings", "Low", 1, 0, rowCount = 9)))
        runCurrent()

        val byId = model.strip.associateBy { it.id }
        assertEquals(RemoteTabStatus.Resolved, byId.getValue("0:Headers").status)
        assertEquals(RemoteTabStatus.Resolved, byId.getValue("1:Strings").status)
        assertEquals(RemoteTabStatus.Resolving, byId.getValue("0:Symbols").status)
        assertEquals("Preparing Symbols…", byId.getValue("0:Symbols").bodyText)
    }

    @Test
    fun aResolvedTabTakesItsPlaceholdersPlace() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Headers")

        gates.answer("0:Symbols", tabResult(tabInfo("0:Symbols", "Symbols", indexInProvider = 1, rowCount = 42)))
        runCurrent()

        assertEquals(listOf("0:Headers", "0:Symbols", "1:Strings"), model.ids())
        val resolved = model.strip[1]
        assertEquals(RemoteTabStatus.Resolved, resolved.status)
        assertNull(resolved.bodyText)
        assertEquals("0:Symbols", assertNotNull(resolved.info).str("id"))
        assertEquals("0:Headers", model.selectedId, "a resolution leaves the selection alone")
    }

    @Test
    fun aPlaceholderThatResolvesToNothingIsRemoved() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()

        gates.answer("0:Symbols", tabResult())
        runCurrent()

        assertEquals(listOf("0:Headers", "1:Strings"), model.ids())
    }

    @Test
    fun removingTheSelectedTabSelectsThePreviousOne() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Symbols")
        assertEquals("0:Symbols", model.selectedId)

        gates.answer("0:Symbols", tabResult())
        runCurrent()

        assertEquals("0:Headers", model.selectedId)
    }

    @Test
    fun removingTheSelectedFirstTabSelectsTheNewFirstOne() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Headers")

        gates.answer("0:Headers", tabResult())
        runCurrent()

        assertEquals("0:Symbols", model.selectedId)
    }

    @Test
    fun theFixedLeadingTabIsThePreviousTabOfTheFirstServerTab() = runTest {
        answerTabs(headers, symbols)
        val model = model(leading = listOf("Sections"))
        model.start()
        runCurrent()
        assertEquals(listOf("Sections", "0:Headers", "0:Symbols"), model.ids())
        model.select("0:Headers")

        gates.answer("0:Headers", tabResult())
        runCurrent()

        assertEquals("Sections", model.selectedId)
    }

    @Test
    fun removingATabThatIsNotSelectedKeepsTheSelection() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Headers")

        gates.answer("1:Strings", tabResult())
        runCurrent()

        assertEquals("0:Headers", model.selectedId)
    }

    @Test
    fun aFailedTabShowsItsMessageAndRetryAsksAgain() = runTest {
        answerTabs(headers, symbols)
        val model = model()
        model.start()
        runCurrent()

        gates.fail("0:Symbols", "tabFailed", "boom")
        runCurrent()
        val failed = model.item("0:Symbols")
        assertEquals(RemoteTabStatus.Failed, failed.status)
        assertEquals("Could not prepare this tab: boom.", failed.bodyText)
        assertFalse(failed.isStatusItem, "a failed named placeholder stays a tab")
        assertEquals(1, fake.tabRequests().count { it == "0:Symbols" })

        model.retry("0:Symbols")
        runCurrent()
        val retrying = model.item("0:Symbols")
        assertEquals(RemoteTabStatus.Resolving, retrying.status)
        assertEquals("Preparing Symbols…", retrying.bodyText)
        assertEquals(2, fake.tabRequests().count { it == "0:Symbols" })

        gates.answer("0:Symbols", tabResult(tabInfo("0:Symbols", "Symbols", indexInProvider = 1)))
        runCurrent()
        assertEquals(RemoteTabStatus.Resolved, model.item("0:Symbols").status)
    }

    @Test
    fun aFailedTabDoesNotAffectItsNeighbours() = runTest {
        answerTabs(headers, symbols)
        val model = model()
        model.start()
        runCurrent()

        gates.fail("0:Symbols", "tabFailed", "boom")
        gates.answer("0:Headers", tabResult(tabInfo("0:Headers", "Headers")))
        runCurrent()

        assertEquals(RemoteTabStatus.Resolved, model.item("0:Headers").status)
        assertEquals(listOf("0:Headers", "0:Symbols"), model.ids())
    }

    // ---------------------------------------------------------------- provider placeholders (status item)

    @Test
    fun aProviderPlaceholderIsAMutedStatusItemAtItsOrderedPosition() = runTest {
        answerTabs(headers, native, strings)
        val model = model()
        model.start()
        runCurrent()

        assertEquals(listOf("0:Headers", "2:*", "1:Strings"), model.ids(), "Low Strings stays after the item")
        val item = model.item("2:*")
        assertTrue(item.isStatusItem)
        assertEquals("Preparing tabs…", item.title)
        assertEquals(RemoteTabStatus.Resolving, item.status)
        assertFalse(item.focusable, "keyboard focus skips the preparing item")
        assertFalse(item.selectable)
        assertEquals("status", item.role)
        assertTrue("2:*" in fake.tabRequests(), "it is resolved like any placeholder")
    }

    @Test
    fun selectingTheStatusItemDoesNothing() = runTest {
        answerTabs(headers, native)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Headers")

        model.select("2:*")

        assertEquals("0:Headers", model.selectedId)
    }

    @Test
    fun aProvidersTabsReplaceItsItemInOrder() = runTest {
        answerTabs(headers, native, strings)
        val model = model()
        model.start()
        runCurrent()

        gates.answer(
            "2:*",
            tabResult(
                tabInfo("2:Beta", "Beta", providerIndex = 2, indexInProvider = 1),
                tabInfo("2:Alpha", "Alpha", providerIndex = 2, indexInProvider = 0),
            ),
        )
        runCurrent()

        assertEquals(listOf("0:Headers", "2:Alpha", "2:Beta", "1:Strings"), model.ids())
        assertTrue(model.strip.none { it.isStatusItem })
        assertTrue(model.strip.filter { it.id.startsWith("2:") }.all { it.status == RemoteTabStatus.Resolved })
    }

    @Test
    fun aProviderThatYieldsNothingLeavesNoItem() = runTest {
        answerTabs(headers, native)
        val model = model()
        model.start()
        runCurrent()

        gates.answer("2:*", tabResult())
        runCurrent()

        assertEquals(listOf("0:Headers"), model.ids())
    }

    @Test
    fun aFailedProviderBecomesAFocusableRetryLink() = runTest {
        answerTabs(native)
        val model = model()
        model.start()
        runCurrent()

        gates.fail("2:*", "tabFailed", "boom")
        runCurrent()

        val item = model.item("2:*")
        assertTrue(item.isStatusItem)
        assertEquals(RemoteTabStatus.Failed, item.status)
        assertEquals("⚠ Tabs unavailable · Retry", item.title)
        assertTrue(item.focusable, "the link is reachable by Tab")
        assertFalse(item.selectable)
        assertNull(model.selectedId)
        assertEquals("Could not prepare the tabs for this file: boom.", model.panelBody, "nothing is selected")

        model.retry("2:*")
        runCurrent()
        assertEquals(2, fake.tabRequests().count { it == "2:*" }, "Retry re-sends hexana/tab")
        assertEquals("Preparing tabs…", model.item("2:*").title)
        assertFalse(model.item("2:*").focusable)

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        runCurrent()
        assertEquals(listOf("2:Sections"), model.ids())
        assertEquals("2:Sections", model.selectedId)
    }

    // ---- many providers: every provider without a name probe has a placeholder, most have no tabs for the file

    private fun providerAt(index: Int) = placeholder("$index:*", "", kind = "provider", providerIndex = index)

    private fun RemoteTabsModel.statusItems(status: RemoteTabStatus) = strip.filter { it.isStatusItem && it.status == status }

    @Test
    fun manyPreparingProvidersShowOnePreparingItem() = runTest {
        answerTabs(headers, providerAt(2), providerAt(3), providerAt(4), providerAt(5))
        val model = model()
        model.start()
        runCurrent()

        assertEquals(1, model.statusItems(RemoteTabStatus.Resolving).size)
        assertEquals(listOf("0:Headers", "2:*"), model.ids(), "the item sits where the first provider's tabs will go")
        assertEquals(setOf("2:*", "3:*", "4:*", "5:*"), fake.tabRequests().filter { it.endsWith(":*") }.toSet(), "each is still resolved")
    }

    @Test
    fun theLastPreparingItemIsTheOnlyOneLeftWhileOthersResolveToNothing() = runTest {
        answerTabs(providerAt(2), providerAt(3), providerAt(4))
        val model = model()
        model.start()
        runCurrent()

        gates.answer("2:*", tabResult())
        gates.answer("3:*", tabResult())
        runCurrent()

        assertEquals(listOf("4:*"), model.ids())
        assertEquals("Preparing tabs…", model.panelBody)

        gates.answer("4:*", tabResult())
        runCurrent()
        assertTrue(model.strip.isEmpty())
    }

    @Test
    fun manyFailedProvidersShowOneRetryLinkAndRetryAsksForEachOfThemAgain() = runTest {
        answerTabs(providerAt(2), providerAt(3), providerAt(4))
        val model = model()
        model.start()
        runCurrent()

        for (id in listOf("2:*", "3:*", "4:*")) gates.fail(id, "tabFailed", "test hook")
        runCurrent()

        val link = model.statusItems(RemoteTabStatus.Failed).single()
        assertEquals("⚠ Tabs unavailable · Retry", link.title)
        assertTrue(link.focusable)
        assertEquals(1, model.strip.size)
        assertEquals("Could not prepare the tabs for this file: test hook.", model.panelBody)

        model.retry(link.id)
        runCurrent()

        assertEquals(listOf(2, 2, 2), listOf("2:*", "3:*", "4:*").map { id -> fake.tabRequests().count { it == id } })
        assertEquals(1, model.statusItems(RemoteTabStatus.Resolving).size)
        assertTrue(model.statusItems(RemoteTabStatus.Failed).isEmpty())

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        gates.answer("3:*", tabResult())
        gates.answer("4:*", tabResult())
        runCurrent()
        assertEquals(listOf("2:Sections"), model.ids())
    }

    @Test
    fun aProviderThatFailedLeavesTheTabsOfTheOnesThatResolved() = runTest {
        answerTabs(providerAt(2), providerAt(3), providerAt(4))
        val model = model()
        model.start()
        runCurrent()

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        gates.fail("3:*", "tabFailed", "boom")
        gates.answer("4:*", tabResult())
        runCurrent()

        assertEquals(listOf("2:Sections", "3:*"), model.ids())
        assertEquals("⚠ Tabs unavailable · Retry", model.item("3:*").title)
        assertEquals("2:Sections", model.selectedId)
        assertNull(model.panelBody)

        model.retry("3:*")
        runCurrent()
        gates.answer("3:*", tabResult(tabInfo("3:Strings", "Strings", providerIndex = 3)))
        runCurrent()
        assertEquals(listOf("2:Sections", "3:Strings"), model.ids())
    }

    @Test
    fun onePreparingItemAndOneFailedItemShowTogether() = runTest {
        answerTabs(providerAt(2), providerAt(3), providerAt(4), providerAt(5))
        val model = model()
        model.start()
        runCurrent()

        gates.fail("2:*", "tabFailed", "boom")
        gates.fail("4:*", "tabFailed", "boom")
        runCurrent()

        assertEquals(1, model.statusItems(RemoteTabStatus.Failed).size)
        assertEquals(1, model.statusItems(RemoteTabStatus.Resolving).size)
        assertEquals(2, model.strip.size)
    }

    @Test
    fun aFailedTabListAndFailedProvidersShareOneRetryLink() = runTest {
        var failList = true
        fake.handlers[RemoteMethods.TABS] = {
            if (failList) throw RemoteRequestException("tabFailed", "probe broke")
            tabsResult(providerAt(2), providerAt(3))
        }
        val model = model()
        model.start()
        runCurrent()
        assertEquals(1, model.statusItems(RemoteTabStatus.Failed).size)

        failList = false
        model.retry(model.strip.single().id)
        runCurrent()
        for (id in listOf("2:*", "3:*")) gates.fail(id, "tabFailed", "boom")
        runCurrent()

        assertEquals(1, model.statusItems(RemoteTabStatus.Failed).size)
        assertEquals(1, model.strip.size)
    }

    @Test
    fun theFinalTabsDoNotDependOnWhichProviderAnswersFirst() = runTest {
        answerTabs(headers, providerAt(2), providerAt(3), providerAt(4))
        val model = model()
        model.start()
        runCurrent()

        gates.answer("4:*", tabResult(tabInfo("4:Zeta", "Zeta", providerIndex = 4)))
        gates.answer("2:*", tabResult(tabInfo("2:Alpha", "Alpha", providerIndex = 2)))
        gates.answer("3:*", tabResult())
        runCurrent()

        assertEquals(listOf("0:Headers", "2:Alpha", "4:Zeta"), model.ids())
    }

    @Test
    fun theFailedProviderMessageIsNotTheBodyWhileATabIsSelected() = runTest {
        answerTabs(headers, native)
        val model = model()
        model.start()
        runCurrent()
        assertEquals("0:Headers", model.selectedId)

        gates.fail("2:*", "tabFailed", "boom")
        runCurrent()

        assertEquals("⚠ Tabs unavailable · Retry", model.item("2:*").title)
        assertNull(model.panelBody, "the selected tab's body shows, not the provider message")
    }

    @Test
    fun whileOnlyTheProviderIsPreparingTheBodySaysSo() = runTest {
        answerTabs(native)
        val model = model()
        model.start()
        runCurrent()

        assertNull(model.selectedId)
        assertEquals("Preparing tabs…", model.panelBody)
        assertNull(model.panelBodySlowText, "no slow line before 10 s")
    }

    @Test
    fun theSlowLineAppearsAfterTenSecondsOfPreparingTabs() = runTest {
        answerTabs(native)
        val model = model()
        model.start()
        runCurrent()

        advanceTimeBy(9_900)
        runCurrent()
        assertNull(model.panelBodySlowText)

        advanceTimeBy(200)
        runCurrent()
        assertEquals("Preparing tabs…", model.panelBody)
        assertEquals("Large files can take a while. The hex view is ready to use.", model.panelBodySlowText)

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        runCurrent()
        assertNull(model.panelBody)
        assertNull(model.panelBodySlowText, "the slow line goes with the preparing body")
    }

    @Test
    fun aFailedTabsListBecomesTheRetryLinkAndRetryAsksForTheListAgain() = runTest {
        var failList = true
        fake.handlers[RemoteMethods.TABS] = {
            if (failList) throw RemoteRequestException("tabFailed", "probe broke")
            tabsResult(headers)
        }
        val model = model()
        model.start()
        runCurrent()

        val item = model.strip.single()
        assertTrue(item.isStatusItem)
        assertEquals(RemoteTabStatus.Failed, item.status)
        assertEquals("⚠ Tabs unavailable · Retry", item.title)
        assertTrue(item.focusable)
        assertEquals("Could not prepare the tabs for this file: probe broke.", model.panelBody)

        failList = false
        model.retry(item.id)
        runCurrent()

        assertEquals(2, fake.methods().count { it == RemoteMethods.TABS })
        assertEquals(listOf("0:Headers"), model.ids())
    }

    // ---------------------------------------------------------------- first selection

    @Test
    fun theFirstTabIsSelectedByDefault() = runTest {
        answerTabs(symbols, headers)
        val model = model()
        assertNull(model.selectedId, "an empty strip selects nothing")
        model.start()
        runCurrent()

        assertEquals("0:Headers", model.selectedId)
    }

    @Test
    fun nothingIsSelectedUntilTheFirstTabInOrderExists() = runTest {
        // The provider's tabs come first in shared order; Strings is already there but must not be selected.
        answerTabs(native, strings)
        val model = model()
        model.start()
        runCurrent()
        assertNull(model.selectedId)

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        runCurrent()

        assertEquals("2:Sections", model.selectedId)
    }

    @Test
    fun aProviderResolvingToNothingLetsTheNextTabBeTheFirst() = runTest {
        answerTabs(native, strings)
        val model = model()
        model.start()
        runCurrent()

        gates.answer("2:*", tabResult())
        runCurrent()

        assertEquals("1:Strings", model.selectedId)
    }

    @Test
    fun aLaterInsertionBeforeTheFirstSelectedTabDoesNotMoveIt() = runTest {
        // Strings (provider 3) becomes the first tab once provider 2 failed; its Retry then inserts tabs before it.
        val later = placeholder("3:Strings", "Strings", providerIndex = 3)
        answerTabs(native, later)
        val model = model()
        model.start()
        runCurrent()
        gates.fail("2:*", "tabFailed", "boom")
        gates.answer("3:Strings", tabResult(tabInfo("3:Strings", "Strings", providerIndex = 3)))
        runCurrent()
        assertEquals("3:Strings", model.selectedId, "the failed item is not a tab, so Strings is first")

        model.retry("2:*")
        runCurrent()
        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        runCurrent()

        assertEquals(listOf("2:Sections", "3:Strings"), model.ids())
        assertEquals("3:Strings", model.selectedId)
    }

    @Test
    fun anInsertionNeverMovesTheSelection() = runTest {
        val provider = placeholder("0:*", "", kind = "provider", providerIndex = 0, indexInProvider = 0)
        answerTabs(provider, symbols)
        val model = model()
        model.start()
        runCurrent()
        model.select("0:Symbols")

        gates.answer("0:*", tabResult(tabInfo("0:Early", "Early", providerIndex = 0, indexInProvider = 0)))
        runCurrent()

        assertEquals(listOf("0:Early", "0:Symbols"), model.ids())
        assertEquals("0:Symbols", model.selectedId)
    }

    @Test
    fun aUserClickBeforeTheFirstSelectionWins() = runTest {
        answerTabs(native, strings)
        val model = model()
        model.start()
        runCurrent()
        model.select("1:Strings")

        gates.answer("2:*", tabResult(tabInfo("2:Sections", "Sections", providerIndex = 2)))
        runCurrent()

        assertEquals("1:Strings", model.selectedId)
    }

    // ---------------------------------------------------------------- restore by id

    @Test
    fun aTabSelectedBeforeAReopenIsSelectedAgainByIdWhenItAppears() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model(restore = "0:Symbols")
        model.start()
        runCurrent()

        assertEquals("0:Symbols", model.selectedId)
    }

    @Test
    fun aRestoredProviderTabIsSelectedWhenItsProviderResolves() = runTest {
        answerTabs(headers, native)
        val model = model(restore = "2:Symbols")
        model.start()
        runCurrent()

        gates.answer(
            "2:*",
            tabResult(
                tabInfo("2:Sections", "Sections", providerIndex = 2, indexInProvider = 0),
                tabInfo("2:Symbols", "Symbols", providerIndex = 2, indexInProvider = 1),
            ),
        )
        runCurrent()

        assertEquals("2:Symbols", model.selectedId)
    }

    @Test
    fun aRestoredIdThatNeverAppearsLeavesTheFirstTabSelected() = runTest {
        answerTabs(headers, symbols)
        val model = model(restore = "0:Gone")
        model.start()
        runCurrent()
        gates.answer("0:Headers", tabResult(tabInfo("0:Headers", "Headers")))
        gates.answer("0:Symbols", tabResult(tabInfo("0:Symbols", "Symbols", indexInProvider = 1)))
        runCurrent()

        assertEquals("0:Headers", model.selectedId)
    }

    @Test
    fun aRestoredIdWhosePlaceholderResolvesToNothingEndsOnThePreviousTabWithoutAnError() = runTest {
        answerTabs(headers, symbols, strings)
        val model = model(restore = "0:Symbols")
        model.start()
        runCurrent()
        assertEquals("0:Symbols", model.selectedId)

        gates.answer("0:Symbols", tabResult())
        runCurrent()

        assertEquals("0:Headers", model.selectedId)
        assertEquals(listOf("0:Headers", "1:Strings"), model.ids())
        assertTrue(model.strip.none { it.status == RemoteTabStatus.Failed }, "no error for a vanished tab")
        assertNull(model.panelBody)
    }

    @Test
    fun aChoiceTheUserMadeBeatsTheRestoredId() = runTest {
        // The restored tab shows up last; by then the user has picked another one.
        val late = placeholder("0:Late", "Late", providerIndex = 0, indexInProvider = 2)
        val provider = placeholder("1:*", "", kind = "provider", providerIndex = 1)
        answerTabs(headers, provider, late)
        val model = model(restore = "1:Wanted")
        model.start()
        runCurrent()
        model.select("0:Late")

        gates.answer("1:*", tabResult(tabInfo("1:Wanted", "Wanted", providerIndex = 1)))
        runCurrent()

        assertEquals("0:Late", model.selectedId)
    }

    @Test
    fun theRestoredIdIsAlsoFoundAmongTheLeadingTabs() = runTest {
        answerTabs(headers)
        val model = model(leading = listOf("Sections"), restore = "Sections")
        model.start()
        runCurrent()

        assertEquals("Sections", model.selectedId)
    }

    // ---------------------------------------------------------------- remainder placeholder

    // A core Wasm provider whose probe lists Data, Exports, Imports, Functions, Custom; Exceptions arrives through the
    // remainder with the key (High, 0, 3, 1): after Functions (3, 0), before Custom (4, 0).
    private val wasmNames = listOf("Data", "Exports", "Imports", "Functions", "Custom")
    private val wasmNamed = wasmNames.mapIndexed { i, name -> placeholder("0:$name", name, providerIndex = 0, indexInProvider = i) }
    private val remainder = placeholder("0:+", "", kind = "remainder", providerIndex = 0, indexInProvider = -1)
    private val exceptions = tabInfo("0:Exceptions", "Exceptions", providerIndex = 0, indexInProvider = 3, subIndex = 1)

    private fun TestScope.resolveWasmNamed(except: String? = null) {
        wasmNames.forEachIndexed { i, name ->
            if (name != except) gates.answer("0:$name", tabResult(tabInfo("0:$name", name, providerIndex = 0, indexInProvider = i)))
        }
        runCurrent()
    }

    @Test
    fun theRemainderHasNoStripItemAndNoBody() = runTest {
        answerTabs(*wasmNamed.toTypedArray(), remainder)
        val model = model()
        model.start()
        runCurrent()

        assertEquals(wasmNames.map { "0:$it" }, model.ids(), "no strip item for the remainder")
        assertTrue(model.strip.none { it.isStatusItem })
        assertEquals("0:Data", model.selectedId, "the remainder does not hold back the first selection")
    }

    @Test
    fun theRemainderIsRequestedOnlyAfterEveryNamedPlaceholderOfItsProviderSettled() = runTest {
        answerTabs(*wasmNamed.toTypedArray(), remainder)
        val model = model()
        model.start()
        runCurrent()
        assertFalse("0:+" in fake.tabRequests(), "not while the named tabs are pending")

        resolveWasmNamed(except = "Custom")
        assertFalse("0:+" in fake.tabRequests(), "not while Custom is pending")

        // A failure settles a placeholder as well as a result does.
        gates.fail("0:Custom", "tabFailed", "boom")
        runCurrent()
        assertEquals(1, fake.tabRequests().count { it == "0:+" })
    }

    @Test
    fun aRemainderTabIsInsertedMidStripAndTheSelectionStays() = runTest {
        answerTabs(*wasmNamed.toTypedArray(), remainder)
        val model = model()
        model.start()
        runCurrent()
        resolveWasmNamed()
        model.select("0:Custom")

        gates.answer("0:+", tabResult(exceptions))
        runCurrent()

        assertEquals(
            listOf("0:Data", "0:Exports", "0:Imports", "0:Functions", "0:Exceptions", "0:Custom"),
            model.ids(),
            "Exceptions (3, 1) sits between Functions (3, 0) and Custom (4, 0)",
        )
        assertEquals("0:Custom", model.selectedId, "a late insertion to the left does not move the selection")
        assertEquals(RemoteTabStatus.Resolved, model.item("0:Exceptions").status)
    }

    @Test
    fun aRemainderThatYieldsNothingOrFailsShowsNothing() = runTest {
        for ((kind, outcome) in listOf("empty" to null, "tabFailed" to "tabFailed", "parseFailed" to "parseFailed")) {
            fake.requests.clear()
            answerTabs(*wasmNamed.toTypedArray(), remainder)
            val model = model()
            model.start()
            runCurrent()
            resolveWasmNamed()
            model.select("0:Functions")

            if (outcome == null) gates.answer("0:+", tabResult()) else gates.fail("0:+", outcome, "remainder broke")
            runCurrent()

            assertEquals(wasmNames.map { "0:$it" }, model.ids(), kind)
            assertTrue(model.strip.none { it.status == RemoteTabStatus.Failed || it.isStatusItem }, kind)
            assertTrue(model.strip.none { it.bodyText?.contains("remainder broke") == true }, kind)
            assertNull(model.panelBody, "$kind: no body state")
            assertEquals("0:Functions", model.selectedId, kind)
        }
    }

    @Test
    fun aRemainderTabBeforeEveryAdvertisedNameDoesNotTakeTheFirstSelection() = runTest {
        val only = placeholder("0:Named", "Named", providerIndex = 0, indexInProvider = 0)
        answerTabs(only, remainder)
        val model = model()
        model.start()
        runCurrent()
        gates.answer("0:Named", tabResult(tabInfo("0:Named", "Named", providerIndex = 0, indexInProvider = 0)))
        runCurrent()
        assertEquals("0:Named", model.selectedId)

        gates.answer("0:+", tabResult(tabInfo("0:Early", "Early", providerIndex = 0, indexInProvider = -1, subIndex = 1)))
        runCurrent()

        assertEquals(listOf("0:Early", "0:Named"), model.ids())
        assertEquals("0:Named", model.selectedId)
    }

    // ---------------------------------------------------------------- parse failed

    @Test
    fun aPlaceholderFailingWithParseFailedIsRemovedWithoutAnError() = runTest {
        answerTabs(headers, symbols, native)
        val model = model()
        model.start()
        runCurrent()

        gates.fail("0:Symbols", "parseFailed", "bad module")
        gates.fail("2:*", "parseFailed", "bad module")
        runCurrent()

        assertEquals(listOf("0:Headers"), model.ids())
        assertTrue(model.strip.none { it.status == RemoteTabStatus.Failed })
        assertTrue(model.strip.none { it.bodyText?.contains("bad module") == true }, "no per-tab parse error")
    }
}
