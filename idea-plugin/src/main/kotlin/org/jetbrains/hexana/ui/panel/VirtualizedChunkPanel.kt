package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import org.jetbrains.jewel.ui.component.HorizontalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.actionSystem.IdeActions
import kotlinx.coroutines.launch
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.format.ChunkId
import org.jetbrains.hexana.document.format.ChunkTree
import org.jetbrains.hexana.document.format.RenderToken
import org.jetbrains.hexana.document.format.RenderTokenKind
import org.jetbrains.hexana.document.format.SectionKind
import org.jetbrains.hexana.document.format.TokenStream
import org.jetbrains.hexana.ui.HexanaTheme
import org.jetbrains.hexana.ui.SearchField
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.Orientation
import org.jetbrains.jewel.ui.component.Divider
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.VerticalScrollbar

// ---------------------------------------------------------------------------
// Common virtualized chunk panel
//
// Provides the shared skeleton for all virtualized binary views:
//   - collapsible section headers with offset info and titles
//   - multiline section body with syntax highlighting via TokenStream
//   - a search bar that accepts both symbol names and offsets
//   - a navigation popup showing named items with back/forward history
//   - a section shortcut bar for quick jumps
//   - a status bar showing current position
//
// Format-specific concerns (editing, badges, async decode, expand states)
// are injected via the [elementContent] slot composable.
// ---------------------------------------------------------------------------

/**
 * A search result produced by the panel's search logic. Implementations
 * provide a display label, optional detail text, and the [ChunkId] to
 * navigate to when the result is picked.
 */
internal interface ChunkSearchResult {
    val label: String
    val detail: String?
    val chunkId: ChunkId
}

/** Simple default implementation of [ChunkSearchResult]. */
internal data class SimpleChunkSearchResult(
    override val label: String,
    override val detail: String? = null,
    override val chunkId: ChunkId,
) : ChunkSearchResult

/**
 * Configuration for the common virtualized chunk panel. Groups the
 * format-specific callbacks that the panel delegates to.
 */
internal data class VirtualizedChunkPanelConfig(
    /** Human-readable section name for display (status bar, shortcut bar). */
    val sectionDisplayName: (SectionKind) -> String,
    /** Syntax-highlighting color for a token kind. */
    val colorForToken: (RenderTokenKind) -> Color = ::defaultColorFor,
    /** Placeholder text for the search bar. */
    val searchPlaceholder: String = "Search by name or offset",
    /**
     * Computes search results for the given query. Called on every keystroke;
     * implementations should be bounded and fast.
     */
    val computeSearchResults: (query: String) -> List<ChunkSearchResult> = { emptyList() },
    /**
     * Number of LazyColumn items a chunk currently occupies. Defaults to 1;
     * override for row-virtualized chunks (e.g. big WAT functions that emit
     * one item per row).
     */
    val itemCountForChunk: (ChunkId) -> Int = { 1 },
    /**
     * Hierarchical section nesting: maps a child [SectionKind] to its parent.
     * When a parent section header is folded, all child section headers (and
     * their elements) are hidden too. Empty by default (flat fold behaviour).
     */
    val sectionParent: Map<SectionKind, SectionKind> = emptyMap(),
    /**
     * Called when the user clicks an offset annotation in a [SelectableTokenRow].
     * Typically scrolls the main hex view to the given byte offset.
     */
    val onOffsetClicked: ((Long) -> Unit)? = null,
    /** Extra content appended to the right side of the status bar. */
    val statusBarExtra: @Composable (() -> Unit)? = null,
)

/**
 * Common virtualized panel that renders a [ChunkTree] as a scrollable
 * [LazyColumn] with collapsible section headers, a search bar, a section
 * shortcut bar, and a status bar.
 *
 * Format-specific element rendering is injected via [elementContent].
 * Format-specific toolbars (e.g. syntax selector) go in [toolbar].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VirtualizedChunkPanel(
    chunkTree: ChunkTree,
    config: VirtualizedChunkPanelConfig,
    modifier: Modifier = Modifier,
    listState: LazyListState? = null,
    foldedSectionsExternal: MutableState<Set<ChunkId>>? = null,
    /** Extra toolbar rendered between the search bar and the chunk list. */
    toolbar: @Composable (() -> Unit)? = null,
    /**
     * Renders a section header row. When null, the default shared header
     * is used (fold arrow + section display name + element count + size).
     */
    sectionHeaderContent: @Composable ((
        chunk: BinaryChunk.SectionHeader,
        folded: Boolean,
        onToggle: () -> Unit,
    ) -> Unit)? = null,
    /**
     * Emits LazyColumn items for an element chunk. Receives the
     * [LazyListScope] so it can emit one or more `item()` calls (e.g.
     * big-func row virtualization emits one item per row). Also receives
     * the navigator for follow-target handling. When null, a single
     * default item is emitted per chunk.
     */
    elementContent: (androidx.compose.foundation.lazy.LazyListScope.(
        chunk: BinaryChunk.Element,
        navigator: ChunkPanelNavigator,
    ) -> Unit)? = null,
    /**
     * Called when a search result is picked. Default navigates to the
     * result's chunkId via the navigator.
     */
    onSearchResultPicked: ((ChunkSearchResult, ChunkPanelNavigator) -> Unit)? = null,
    /**
     * Panel-level key event handler, called before the panel's own
     * back/forward/goto shortcuts. Return true to consume the event.
     */
    extraKeyHandler: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null,
    /**
     * Called once the navigator is created, so callers can hold a reference
     * for external navigation (e.g. goto-offset bar in a toolbar slot).
     */
    onNavigatorReady: ((ChunkPanelNavigator) -> Unit)? = null,
    /** When false, the section shortcut bar is hidden. */
    showSectionShortcutBar: Boolean = true,
) {
    val effectiveListState = listState ?: rememberLazyListState()
    val foldedSectionsState: MutableState<Set<ChunkId>> =
        foldedSectionsExternal ?: remember { mutableStateOf(emptySet()) }
    var foldedSections by foldedSectionsState

    val scope = rememberCoroutineScope()
    val navHistory = remember { ChunkNavHistoryState() }
    val navigator = remember(chunkTree, effectiveListState) {
        ChunkPanelNavigator(
            chunkTree = chunkTree,
            listState = effectiveListState,
            foldedSectionsState = foldedSectionsState,
            scope = scope,
            history = navHistory,
            itemCountForChunk = config.itemCountForChunk,
            sectionParent = config.sectionParent,
        )
    }
    onNavigatorReady?.invoke(navigator)

    // Precompute a prefix-sum of emitted item counts so that mapping a
    // LazyColumn item index back to a chunk index is O(log n) instead of O(n).
    // This avoids an O(n) scan on every scroll frame inside derivedStateOf.
    //
    // It has to count what the LazyColumn below actually emits, which means
    // honouring the same fold rules: a folded section's elements contribute
    // nothing, and a child header under a folded ancestor is not emitted at
    // all. Both inputs also change while the panel is open — the reader folds
    // sections, and formats that decode lazily report a growing item count per
    // chunk — so this is derived state rather than a plain remember, which
    // would freeze the mapping at its first value and leave the status bar
    // naming the wrong chunk. Only the status bar reads it, so scroll frames
    // still do not recompose this composable.
    val chunkItemPrefixSums = remember(chunkTree, config) {
        derivedStateOf {
            val n = chunkTree.totalChunks
            val sums = IntArray(n)
            val folded = foldedSectionsState.value
            var acc = 0
            var hidden = false
            var ancestorHidden = false
            for (i in 0 until n) {
                when (val chunk = chunkTree.chunkAt(i)) {
                    is BinaryChunk.SectionHeader -> {
                        val parentKind = config.sectionParent[chunk.kind]
                        if (parentKind == null) {
                            val selfFolded = chunk.id in folded
                            ancestorHidden = selfFolded
                            hidden = selfFolded
                            acc++
                        } else if (!ancestorHidden) {
                            hidden = chunk.id in folded
                            acc++
                        }
                    }
                    is BinaryChunk.Element ->
                        if (!hidden && !ancestorHidden) acc += config.itemCountForChunk(chunk.id)
                }
                sums[i] = acc
            }
            sums
        }
    }

    // NOTE: firstVisibleChunkIndex is intentionally NOT read at this scope.
    // Reading scroll-dependent derived state here would cause the entire
    // VirtualizedChunkPanel (including the O(n) LazyColumn builder) to
    // recompose on every scroll frame. Instead, the prefix sums and list
    // state are passed to ChunkPanelStatusBar which computes the index
    // internally, limiting recomposition to the status bar alone.

    var searchQuery by remember { mutableStateOf(TextFieldValue("")) }
    val searchResults = remember(searchQuery.text, chunkTree) {
        val formatResults = config.computeSearchResults(searchQuery.text)
        val offsetResults = searchChunksByOffset(searchQuery.text, chunkTree, config.sectionDisplayName)
        if (offsetResults.isEmpty()) formatResults else formatResults + offsetResults
    }

    var gotoPopupOpen by remember { mutableStateOf(false) }

    val panelKeyHandler: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = handler@{ event ->
        if (event.type != KeyEventType.KeyDown) return@handler false
        if (KeymapShortcuts.isModifierOnly(event)) return@handler false
        // Let the caller handle keys first.
        if (extraKeyHandler?.invoke(event) == true) return@handler true
        val back = KeymapShortcuts.matches(event, IdeActions.ACTION_GOTO_BACK)
        val fwd = KeymapShortcuts.matches(event, IdeActions.ACTION_GOTO_FORWARD)
        val goto = KeymapShortcuts.matches(event, "GotoSymbol")
        when {
            back -> navigator.back()
            fwd -> navigator.forward()
            goto -> { gotoPopupOpen = true; true }
            else -> false
        }
    }

    CompositionLocalProvider(LocalOffsetClickHandler provides config.onOffsetClicked) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(HexanaTheme.backgroundColor)
            .onPreviewKeyEvent(panelKeyHandler),
    ) {
        ChunkPanelSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            results = searchResults,
            placeholder = config.searchPlaceholder,
            colorForToken = config.colorForToken,
            onResultPicked = { result ->
                if (onSearchResultPicked != null) {
                    onSearchResultPicked(result, navigator)
                } else {
                    navigator.gotoChunk(result.chunkId)
                }
                searchQuery = TextFieldValue("")
            },
        )
        if (showSectionShortcutBar) {
            ChunkPanelSectionShortcutBar(
                chunkTree = chunkTree,
                navigator = navigator,
                sectionDisplayName = config.sectionDisplayName,
                sectionParent = config.sectionParent,
            )
        }
        toolbar?.invoke()
        SelectionContainer(modifier = Modifier.fillMaxWidth().weight(1f)) {
          // Rows keep their natural width and the listing scrolls sideways when it is wider than
          // the pane (e.g. tabs docked beside the hex view), instead of wrapping each row into a
          // narrow column. The list is as wide as the widest row laid out since the last fold change.
          val rowWidths = remember(chunkTree) { ChunkRowWidthTracker() }
          // Folding can hide the row that set the width; start over, and the rows still shown
          // report their widths again as the narrower list re-measures them.
          LaunchedEffect(rowWidths, foldedSectionsState) {
              snapshotFlow { foldedSectionsState.value }.drop(1).collect { rowWidths.widest = 0 }
          }
          val horizontalScroll = rememberScrollState()
          BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val viewportPx = constraints.maxWidth
            val contentPx = maxOf(viewportPx, rowWidths.widest)
            val density = LocalDensity.current
            Box(modifier = Modifier.fillMaxSize().horizontalScroll(horizontalScroll)) {
            LazyColumn(
                state = effectiveListState,
                modifier = Modifier.width(with(density) { contentPx.toDp() }).fillMaxHeight(),
                // The horizontal scrollbar overlays the bottom edge; keep the last row clear of it.
                contentPadding = PaddingValues(bottom = if (contentPx > viewportPx) HORIZONTAL_SCROLLBAR_GUTTER else 0.dp),
            ) {
            with(WidthTrackingLazyListScope(this, rowWidths)) {
                // `hidden` tracks the nearest section header's fold state (flat).
                // `ancestorHidden` is set when a parent-level header (per
                // sectionParent) is folded, hiding all child headers + elements.
                var hidden = false
                var ancestorHidden = false
                for (i in 0 until chunkTree.totalChunks) {
                    val chunk = chunkTree.chunkAt(i)
                    when (chunk) {
                        is BinaryChunk.SectionHeader -> {
                            val parentKind = config.sectionParent[chunk.kind]
                            if (parentKind == null) {
                                // Top-level header: update ancestorHidden for children.
                                val selfFolded = chunk.id in foldedSections
                                ancestorHidden = selfFolded
                                hidden = selfFolded
                            } else {
                                // Child header: hidden when ancestor is folded.
                                if (ancestorHidden) { continue }
                                hidden = chunk.id in foldedSections
                            }
                            val isFolded = hidden
                            stickyHeader(key = chunk.id) {
                                if (sectionHeaderContent != null) {
                                    sectionHeaderContent(chunk, isFolded) {
                                        foldedSections = if (chunk.id in foldedSections) {
                                            foldedSections - chunk.id
                                        } else {
                                            foldedSections + chunk.id
                                        }
                                    }
                                } else {
                                    DefaultSectionHeaderRow(
                                        chunk = chunk,
                                        folded = isFolded,
                                        sectionDisplayName = config.sectionDisplayName,
                                        onToggle = {
                                            foldedSections = if (chunk.id in foldedSections) {
                                                foldedSections - chunk.id
                                            } else {
                                                foldedSections + chunk.id
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        is BinaryChunk.Element -> {
                            if (!hidden && !ancestorHidden) {
                                if (elementContent != null) {
                                    elementContent(chunk, navigator)
                                } else {
                                    item(key = chunk.id) {
                                        DefaultElementRow(chunk, config.colorForToken)
                                    }
                                }
                            }
                        }
                    }
                }
            } // with
            } // LazyColumn
            } // horizontal scroll
            // Outside the scrolled content, so they stay on the visible edges.
            VerticalScrollbar(effectiveListState, modifier = Modifier.align(Alignment.CenterEnd))
            if (contentPx > viewportPx) {
                HorizontalScrollbar(horizontalScroll, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth())
            }
          }
        }
        ChunkPanelStatusBar(
            chunkTree = chunkTree,
            listState = effectiveListState,
            chunkItemPrefixSums = chunkItemPrefixSums,
            sectionDisplayName = config.sectionDisplayName,
            extra = config.statusBarExtra,
        )
    }
    } // CompositionLocalProvider
}

// ---------------------------------------------------------------------------
// Row widths (horizontal scrolling)
// ---------------------------------------------------------------------------

/** Room reserved below the rows for the overlaying horizontal scrollbar, as in `RowDetailPanel`. */
private val HORIZONTAL_SCROLLBAR_GUTTER = 10.dp

/** The widest natural row width, in px, of a listing; grows as rows are laid out, reset on fold changes. */
private class ChunkRowWidthTracker {
    var widest by mutableIntStateOf(0)
}

/**
 * Lays a row out at the listing's width (so backgrounds and `fillMaxWidth` rows span it) and
 * reports the row's natural, unwrapped width — its max intrinsic width — so the listing can
 * grow to fit it. A row whose content cannot answer intrinsics (a lazy or subcompose layout)
 * just takes the listing's width.
 */
private fun Modifier.naturalWidthRow(tracker: ChunkRowWidthTracker): Modifier = layout { measurable, constraints ->
    val natural = try {
        measurable.maxIntrinsicWidth(constraints.maxHeight)
    } catch (_: IllegalStateException) {
        0
    }
    if (natural > tracker.widest) tracker.widest = natural
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else maxOf(natural, constraints.minWidth)
    val placeable = measurable.measure(
        Constraints(minWidth = width, maxWidth = width, minHeight = constraints.minHeight, maxHeight = constraints.maxHeight),
    )
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * A [LazyListScope] that wraps every item — including those the panels' `elementContent`
 * emits — in [naturalWidthRow], so the listing learns how wide its rows are.
 */
private class WidthTrackingLazyListScope(
    private val delegate: LazyListScope,
    tracker: ChunkRowWidthTracker,
) : LazyListScope {
    /** Built once; item lambdas must not reach this scope's members (the lazy DSL marker forbids it). */
    private val rowModifier: Modifier = Modifier.naturalWidthRow(tracker)

    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        val modifier = rowModifier
        delegate.item(key, contentType) {
            val itemScope = this
            Box(modifier = modifier) { itemScope.content() }
        }
    }

    override fun items(
        count: Int,
        key: ((index: Int) -> Any)?,
        contentType: (index: Int) -> Any?,
        itemContent: @Composable LazyItemScope.(index: Int) -> Unit,
    ) {
        val modifier = rowModifier
        delegate.items(count, key, contentType) { index ->
            val itemScope = this
            Box(modifier = modifier) { itemScope.itemContent(index) }
        }
    }

    @ExperimentalFoundationApi
    override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(Int) -> Unit) {
        val modifier = rowModifier
        delegate.stickyHeader(key, contentType) { index ->
            val itemScope = this
            Box(modifier = modifier) { itemScope.content(index) }
        }
    }
}

// ---------------------------------------------------------------------------
// Navigator
// ---------------------------------------------------------------------------

/** Navigation target: a chunk id + optional row index within the chunk. */
internal data class ChunkNavTarget(val chunkId: ChunkId, val rowIdx: Int? = null)

/**
 * Browser-style back / forward stacks plus the current position. Held in a
 * panel slot that survives rebuilds so navigation history is not erased.
 */
internal class ChunkNavHistoryState {
    val back: MutableList<ChunkNavTarget> = mutableListOf()
    val forward: MutableList<ChunkNavTarget> = mutableListOf()
    var current: ChunkNavTarget? = null
}

/**
 * Generic navigator for [VirtualizedChunkPanel]. Handles scroll-to-chunk,
 * unfold-section-containing, and back/forward history. Format-specific
 * navigation (e.g. funcIdx resolution) is built on top of this.
 */
internal class ChunkPanelNavigator(
    private val chunkTree: ChunkTree,
    private val listState: LazyListState,
    private val foldedSectionsState: MutableState<Set<ChunkId>>,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val history: ChunkNavHistoryState,
    private val itemCountForChunk: (ChunkId) -> Int = { 1 },
    private val sectionParent: Map<SectionKind, SectionKind> = emptyMap(),
) {
    fun gotoChunk(chunkId: ChunkId, recordHistory: Boolean = true): Boolean {
        val target = ChunkNavTarget(chunkId = chunkId)
        if (chunkTree.chunkForId(chunkId) == null) return false
        if (recordHistory) {
            history.current?.let { history.back += it }
            history.forward.clear()
        }
        history.current = target
        scope.launch { scrollTo(target) }
        return true
    }

    fun back(): Boolean {
        val prev = history.back.removeLastOrNull() ?: return false
        history.current?.let { history.forward += it }
        history.current = prev
        scope.launch { scrollTo(prev) }
        return true
    }

    fun forward(): Boolean {
        val next = history.forward.removeLastOrNull() ?: return false
        history.current?.let { history.back += it }
        history.current = next
        scope.launch { scrollTo(next) }
        return true
    }

    val canBack: Boolean get() = history.back.isNotEmpty()
    val canForward: Boolean get() = history.forward.isNotEmpty()

    private suspend fun scrollTo(target: ChunkNavTarget) {
        unfoldSectionContaining(target.chunkId)
        val lazyIdx = computeLazyItemIndex(target.chunkId)
        if (lazyIdx >= 0) {
            val chunkIdx = chunkTree.chunkForId(target.chunkId)
            val isSectionHeader = chunkIdx != null && chunkTree.chunkAt(chunkIdx) is BinaryChunk.SectionHeader
            if (isSectionHeader) {
                // Section headers become sticky — scroll directly to them.
                listState.scrollToItem(lazyIdx)
            } else {
                // Scroll one item earlier so the target isn't hidden behind
                // the sticky section header that Compose pins at the top.
                listState.scrollToItem(maxOf(0, lazyIdx - 1))
                // After the initial scroll the sticky header is the first
                // visible item. Read its height and scroll the preceding
                // item by that amount so the target's top edge clears it.
                val headerHeight = listState.layoutInfo.visibleItemsInfo
                    .firstOrNull()
                    ?.size ?: 0
                if (lazyIdx > 0 && headerHeight > 0) {
                    listState.scrollToItem(lazyIdx - 1, headerHeight)
                }
            }
        }
    }

    private fun computeLazyItemIndex(chunkId: ChunkId): Int {
        var cursor = 0
        var hidden = false
        var ancestorHidden = false
        val folded = foldedSectionsState.value
        for (i in 0 until chunkTree.totalChunks) {
            val c = chunkTree.chunkAt(i)
            when (c) {
                is BinaryChunk.SectionHeader -> {
                    val parentKind = sectionParent[c.kind]
                    if (parentKind == null) {
                        val selfFolded = c.id in folded
                        ancestorHidden = selfFolded
                        hidden = selfFolded
                    } else {
                        if (ancestorHidden) {
                            if (c.id == chunkId) return -1
                            continue
                        }
                        hidden = c.id in folded
                    }
                    if (c.id == chunkId) return cursor
                    cursor++
                }
                is BinaryChunk.Element -> {
                    if (!hidden && !ancestorHidden) {
                        if (c.id == chunkId) return cursor
                        cursor += itemCountForChunk(c.id)
                    }
                }
            }
        }
        return -1
    }

    private fun unfoldSectionContaining(chunkId: ChunkId) {
        // Collect all ancestor section headers on the path to the target chunk
        // and unfold every one of them so the target becomes visible.
        val headerStack = mutableListOf<ChunkId>()
        for (i in 0 until chunkTree.totalChunks) {
            val c = chunkTree.chunkAt(i)
            when (c) {
                is BinaryChunk.SectionHeader -> {
                    if (sectionParent[c.kind] == null) headerStack.clear()
                    headerStack += c.id
                }
                is BinaryChunk.Element -> if (c.id == chunkId) {
                    var updated = foldedSectionsState.value
                    for (hdr in headerStack) updated = updated - hdr
                    foldedSectionsState.value = updated
                    return
                }
            }
        }
        // Handle the case where chunkId is a SectionHeader itself.
        val idx = chunkTree.chunkForId(chunkId) ?: return
        val target = chunkTree.chunkAt(idx)
        if (target is BinaryChunk.SectionHeader && sectionParent[target.kind] != null) {
            val ancestors = mutableListOf<ChunkId>()
            for (j in 0 until idx) {
                val h = chunkTree.chunkAt(j)
                if (h is BinaryChunk.SectionHeader) {
                    if (sectionParent[h.kind] == null) ancestors.clear()
                    ancestors += h.id
                }
            }
            var updated = foldedSectionsState.value
            for (hdr in ancestors) updated = updated - hdr
            foldedSectionsState.value = updated
        }
    }

}

// ---------------------------------------------------------------------------
// Offset-based search
// ---------------------------------------------------------------------------

/**
 * Returns `true` when [text] looks like a hex string — either with a `0x`/`0X`
 * prefix or a bare string of hex digits (at least 2 chars to avoid matching
 * single decimal digits like "3").
 */
private fun looksLikeHex(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("0x", ignoreCase = true)) {
        return trimmed.length > 2 && trimmed.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
    // Bare hex: require at least 2 chars and all hex digits.
    // Also require at least one letter a-f to distinguish from plain decimal numbers.
    return trimmed.length >= 2 &&
        trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
        trimmed.any { it in 'a'..'f' || it in 'A'..'F' }
}

/**
 * Searches the [chunkTree] for chunks whose byte-range offset (formatted as
 * hex) contains the query substring. Returns up to 30 results. Only called
 * when the query [looksLikeHex].
 */
private fun searchChunksByOffset(
    query: String,
    chunkTree: ChunkTree,
    sectionDisplayName: (SectionKind) -> String,
    limit: Int = 30,
): List<ChunkSearchResult> {
    val trimmed = query.trim()
    if (!looksLikeHex(trimmed)) return emptyList()
    val needle = if (trimmed.startsWith("0x", ignoreCase = true)) {
        trimmed.substring(2).lowercase()
    } else {
        trimmed.lowercase()
    }
    if (needle.isEmpty()) return emptyList()

    val results = ArrayList<ChunkSearchResult>(limit)

    // When the query is a full 0x-prefixed offset, add a "Go to offset" item
    // first that jumps to the chunk containing that exact byte offset.
    var gotoChunkId: ChunkId? = null
    if (trimmed.startsWith("0x", ignoreCase = true)) {
        val exactOffset = needle.toLongOrNull(radix = 16)
        if (exactOffset != null) {
            val chunkIdx = chunkTree.chunkContainingByte(exactOffset)
            if (chunkIdx != null) {
                val target = chunkTree.chunkAt(chunkIdx)
                gotoChunkId = target.id
                results += SimpleChunkSearchResult(
                    label = "Go to offset $trimmed",
                    detail = when (target) {
                        is BinaryChunk.SectionHeader -> sectionDisplayName(target.kind)
                        is BinaryChunk.Element -> target.displayName ?: "${sectionDisplayName(target.kind)}[${target.indexInSection}]"
                    },
                    chunkId = target.id,
                )
            }
        }
    }

    for (i in 0 until chunkTree.totalChunks) {
        if (results.size >= limit) break
        val chunk = chunkTree.chunkAt(i)
        // Skip the chunk already covered by the "Go to offset" item above.
        if (chunk.id == gotoChunkId) continue
        val offsetHex = chunk.byteRange.first.toString(16).lowercase()
        if (needle in offsetHex) {
            val label = when (chunk) {
                is BinaryChunk.SectionHeader -> sectionDisplayName(chunk.kind)
                is BinaryChunk.Element -> chunk.displayName ?: "${sectionDisplayName(chunk.kind)}[${chunk.indexInSection}]"
            }
            results += SimpleChunkSearchResult(
                label = label,
                detail = "@ 0x${offsetHex.uppercase()}",
                chunkId = chunk.id,
            )
        }
    }
    return results
}

// ---------------------------------------------------------------------------
// Search bar
// ---------------------------------------------------------------------------

@Composable
private fun ChunkPanelSearchBar(
    query: TextFieldValue,
    onQueryChange: (TextFieldValue) -> Unit,
    results: List<ChunkSearchResult>,
    placeholder: String,
    colorForToken: (RenderTokenKind) -> Color,
    onResultPicked: (ChunkSearchResult) -> Unit,
) {
    // Index of the currently highlighted suggestion (arrow-key navigable).
    // Defaults to 0 (first item) whenever results change.
    var selectedIndex by remember { mutableStateOf(0) }
    LaunchedEffect(results) { selectedIndex = 0 }

    Column(modifier = Modifier.fillMaxWidth()) {
        SearchField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = placeholder,
            modifier = Modifier.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> {
                        if (results.isNotEmpty()) {
                            selectedIndex = (selectedIndex + 1).coerceAtMost(results.size - 1)
                        }
                        true
                    }
                    Key.DirectionUp -> {
                        if (results.isNotEmpty()) {
                            selectedIndex = (selectedIndex - 1).coerceAtLeast(0)
                        }
                        true
                    }
                    Key.Enter -> {
                        results.getOrNull(selectedIndex)?.let(onResultPicked)
                        true
                    }
                    else -> false
                }
            },
        )
        if (results.isNotEmpty()) {
            val suggestionsListState = rememberLazyListState()
            // Keep the selected item scrolled into view.
            LaunchedEffect(selectedIndex) {
                suggestionsListState.animateScrollToItem(selectedIndex)
            }
            val highlightColor = if (JewelTheme.isDark) Color(0xFF2E436E) else Color(0xFFD0DEF7)
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                LazyColumn(state = suggestionsListState, modifier = Modifier.fillMaxWidth()) {
                    itemsIndexed(results) { index, result ->
                        val bg = if (index == selectedIndex) highlightColor else Color.Transparent
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .clickable { onResultPicked(result) }
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text(
                                result.label,
                                style = TextStyle(fontFamily = FontFamily.Monospace),
                            )
                            val detail = result.detail
                            if (detail != null) {
                                Text(
                                    detail,
                                    style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    color = HexanaTheme.hexTextColor,
                                ),
                            )
                        }
                    }
                }
                }
                VerticalScrollbar(suggestionsListState, modifier = Modifier.align(Alignment.CenterEnd))
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Section shortcut bar
// ---------------------------------------------------------------------------

@Composable
internal fun ChunkPanelSectionShortcutBar(
    chunkTree: ChunkTree,
    navigator: ChunkPanelNavigator,
    sectionDisplayName: (SectionKind) -> String,
    sectionParent: Map<SectionKind, SectionKind> = emptyMap(),
) {
    val entries: List<Pair<ChunkId, String>> = remember(chunkTree) {
        val out = ArrayList<Pair<ChunkId, String>>()
        val nameCounts = HashMap<String, Int>()
        for (i in 0 until chunkTree.totalChunks) {
            val c = chunkTree.chunkAt(i)
            if (c is BinaryChunk.SectionHeader && c.kind !in sectionParent) {
                val symbolicName = (c.id as? ChunkId.Symbolic)?.name
                val base = symbolicName ?: sectionDisplayName(c.kind)
                val count = nameCounts[base] ?: 0
                nameCounts[base] = count + 1
                val label = if (count == 0) base else "$base#$count"
                out += c.id to label
            }
        }
        out
    }
    if (entries.isEmpty()) return

    val scroll = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(HexanaTheme.backgroundColor)
            .horizontalScroll(scroll)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for ((chunkId, label) in entries) {
            Text(
                text = label,
                style = CHUNK_PANEL_ROW_TEXT_STYLE.copy(
                    color = HexanaTheme.textColor,
                    fontWeight = FontWeight.Bold,
                ),
                modifier = Modifier.clickable {
                    navigator.gotoChunk(chunkId)
                },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Default section header
// ---------------------------------------------------------------------------

@Composable
private fun DefaultSectionHeaderRow(
    chunk: BinaryChunk.SectionHeader,
    folded: Boolean,
    sectionDisplayName: (SectionKind) -> String,
    onToggle: () -> Unit,
) {
    val bg = if (JewelTheme.isDark) Color(0xFF2B2D30) else Color(0xFFEBECF0)
    val textStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = HexanaTheme.textColor,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "0x${chunk.byteRange.first.toString(16).uppercase().padStart(8, '0')}",
            style = textStyle.copy(color = HexanaTheme.hexTextColor),
        )
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(start = 8.dp))
        Text(
            text = if (folded) "▶" else "▼",
            style = textStyle.copy(color = HexanaTheme.hexTextColor),
        )
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(start = 8.dp))
        Text(
            text = "(${sectionDisplayName(chunk.kind)})  " +
                "${chunk.elementCount} entries · ${chunkFormatBytes(chunk.totalSize)}",
            style = textStyle,
        )
    }
}

// ---------------------------------------------------------------------------
// Default element row
// ---------------------------------------------------------------------------

@Composable
private fun DefaultElementRow(
    chunk: BinaryChunk.Element,
    colorForToken: (RenderTokenKind) -> Color,
) {
    val name = chunk.displayName ?: "${chunk.kind.id}#${chunk.indexInSection}"
    Text(
        text = "(; $name @ 0x${chunk.byteRange.first.toString(16).uppercase()} ;)",
        style = CHUNK_PANEL_ROW_TEXT_STYLE.copy(color = colorForToken(RenderTokenKind.COMMENT)),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
    )
}

// ---------------------------------------------------------------------------
// Status bar
// ---------------------------------------------------------------------------

@Composable
private fun ChunkPanelStatusBar(
    chunkTree: ChunkTree,
    listState: LazyListState,
    /** Prefix sums of emitted items per chunk; recomputed as folds and lazy decoding change them. */
    chunkItemPrefixSums: State<IntArray>,
    sectionDisplayName: (SectionKind) -> String,
    extra: @Composable (() -> Unit)? = null,
) {
    // Compute the first visible chunk index inside the status bar so that
    // scroll-dependent state reads are scoped here and do NOT cause the
    // parent VirtualizedChunkPanel (with its O(n) LazyColumn builder) to
    // recompose on every scroll frame.
    val currentIndex by remember(listState, chunkItemPrefixSums) {
        derivedStateOf {
            val targetItem = listState.firstVisibleItemIndex
            val sums = chunkItemPrefixSums.value
            if (sums.isEmpty()) {
                0
            } else {
                var lo = 0
                var hi = sums.size - 1
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (sums[mid] <= targetItem) lo = mid + 1 else hi = mid
                }
                lo
            }
        }
    }
    Divider(orientation = Orientation.Horizontal, thickness = 1.dp, modifier = Modifier.fillMaxWidth())
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(HexanaTheme.backgroundColor)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val style = TextStyle(
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = HexanaTheme.hexTextColor,
        )
        if (chunkTree.totalChunks == 0) {
            Text("No chunks", style = style)
            return@Row
        }
        val chunk = chunkTree.chunkAt(currentIndex.coerceAtMost(chunkTree.totalChunks - 1))
        val sectionLabel = sectionDisplayName(chunk.kind)
        val offsetLabel = "0x${chunk.byteRange.first.toString(16).uppercase().padStart(8, '0')}"
        val nameLabel = when (chunk) {
            is BinaryChunk.Element -> chunk.displayName ?: "${sectionLabel}#${chunk.indexInSection}"
            is BinaryChunk.SectionHeader -> {
                val symbolicName = (chunk.id as? ChunkId.Symbolic)?.name
                symbolicName ?: "(section header)"
            }
        }
        Text("Chunk ${currentIndex + 1} / ${chunkTree.totalChunks}", style = style)
        Text("Section: $sectionLabel", style = style)
        Text("Offset: $offsetLabel", style = style)
        Text(nameLabel, style = style, modifier = Modifier.weight(1f), softWrap = true)
        if (extra != null) {
            extra()
        }
    }
}

// ---------------------------------------------------------------------------
// Shared utilities
// ---------------------------------------------------------------------------

/** Shared monospace text style for chunk panel rows. */
internal val CHUNK_PANEL_ROW_TEXT_STYLE = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 12.sp,
    color = Color.Unspecified,
)

/** Default syntax-highlighting color scheme. */
internal fun defaultColorFor(kind: RenderTokenKind): Color = when (kind) {
    RenderTokenKind.KEYWORD -> Color(0xFF569CD6)
    RenderTokenKind.IDENTIFIER -> Color(0xFF9CDCFE)
    RenderTokenKind.NUMBER -> Color(0xFFB5CEA8)
    RenderTokenKind.STRING -> Color(0xFFCE9178)
    RenderTokenKind.COMMENT -> Color(0xFF7F848E)
    RenderTokenKind.OFFSET_ANNOTATION -> Color(0xFFD7BA7D)
    RenderTokenKind.TYPE_REF -> Color(0xFF4EC9B0)
    RenderTokenKind.FUNC_REF -> Color(0xFFDCDCAA)
    RenderTokenKind.ERROR -> Color(0xFFF44747)
    else -> Color.Unspecified
}

/** Background of the row where the debugger stopped. The text on it has the colours of [LocalTokenColors]. */
internal fun executionRowBackground(isDark: Boolean): Color =
    if (isDark) Color(0xFF2D5A27).copy(alpha = 0.35f) else Color(0xFFD2EFCE)

/** [defaultColorFor], dark enough to be read on the light [executionRowBackground]. */
internal fun lightExecutionRowColorFor(kind: RenderTokenKind): Color {
    val color = defaultColorFor(kind)
    return if (color.isSpecified) lerp(color, Color.Black, 0.45f) else color
}

/** Token colours of the rows below, for a row with a background of its own. */
internal val LocalTokenColors = compositionLocalOf<(RenderTokenKind) -> Color> { ::defaultColorFor }

/**
 * Composition-local callback for offset-annotation clicks. Provided by
 * [VirtualizedChunkPanel] from [VirtualizedChunkPanelConfig.onOffsetClicked]
 * so that every [SelectableTokenRow] inside the panel automatically makes
 * offset tokens clickable without explicit parameter threading.
 */
internal val LocalOffsetClickHandler = compositionLocalOf<((Long) -> Unit)?> { null }

/** Token kinds that form the structural prefix (offset gutter, hex bytes, indent). */
internal val STRUCTURAL_PREFIX_KINDS = setOf(
    RenderTokenKind.OFFSET_ANNOTATION,
    RenderTokenKind.RAW_BYTES,
    RenderTokenKind.WHITESPACE,
)

/**
 * Renders a token list as a [Row] where the structural prefix (offsets, hex bytes,
 * whitespace) is wrapped in [DisableSelection] so only the content tokens are
 * selectable when inside a [SelectionContainer]. Must be called from within a
 * [SelectionContainer] scope for the selection gating to take effect.
 */
@Composable
internal fun SelectableTokenRow(
    tokens: List<RenderToken>,
    style: TextStyle = CHUNK_PANEL_ROW_TEXT_STYLE,
    color: Color = Color.Unspecified,
    colorForToken: (RenderTokenKind) -> Color = LocalTokenColors.current,
    modifier: Modifier = Modifier,
    onOffsetClicked: ((Long) -> Unit)? = null,
) {
    val effectiveOnOffsetClicked = onOffsetClicked ?: LocalOffsetClickHandler.current
    val prefixEnd = tokens.indexOfFirst { it.kind !in STRUCTURAL_PREFIX_KINDS }
    if (prefixEnd <= 0) {
        // No prefix or all-prefix — render as a single Text.
        Text(
            text = tokens.toHighlightedAnnotatedString(colorForToken),
            style = style.copy(color = color),
            modifier = modifier,
        )
        return
    }
    val prefixTokens = tokens.subList(0, prefixEnd)
    val contentTokens = tokens.subList(prefixEnd, tokens.size)
    Row(modifier = modifier) {
        DisableSelection {
            if (effectiveOnOffsetClicked != null) {
                // Render offset tokens as clickable; others as plain text.
                for (token in prefixTokens) {
                    val offset = token.sourceOffset
                    if (token.kind == RenderTokenKind.OFFSET_ANNOTATION && offset != null) {
                        Text(
                            text = AnnotatedString(token.text, SpanStyle(color = colorForToken(token.kind))),
                            style = style.copy(color = color),
                            modifier = Modifier.clickable { effectiveOnOffsetClicked(offset) },
                        )
                    } else {
                        Text(
                            text = AnnotatedString(token.text, SpanStyle(color = colorForToken(token.kind))),
                            style = style.copy(color = color),
                        )
                    }
                }
            } else {
                Text(
                    text = prefixTokens.toHighlightedAnnotatedString(colorForToken),
                    style = style.copy(color = color),
                )
            }
        }
        Text(
            text = contentTokens.toHighlightedAnnotatedString(colorForToken),
            style = style.copy(color = color),
        )
    }
}

/** Converts a list of [RenderToken]s to an [AnnotatedString] with syntax highlighting. */
internal fun List<RenderToken>.toHighlightedAnnotatedString(
    colorForToken: (RenderTokenKind) -> Color = ::defaultColorFor,
): AnnotatedString = buildAnnotatedString {
    for (t in this@toHighlightedAnnotatedString) {
        if (t.kind == RenderTokenKind.LINE_BREAK) continue
        withStyle(SpanStyle(color = colorForToken(t.kind))) {
            append(t.text)
        }
    }
}

/** Converts a [TokenStream] to an [AnnotatedString] with syntax highlighting. */
internal fun TokenStream.toHighlightedAnnotatedString(
    colorForToken: (RenderTokenKind) -> Color = ::defaultColorFor,
): AnnotatedString = tokens.toHighlightedAnnotatedString(colorForToken)

/** Splits a flat token list into lines at [RenderTokenKind.LINE_BREAK] boundaries. */
internal fun splitTokensIntoLines(tokens: List<RenderToken>): List<List<RenderToken>> {
    if (tokens.isEmpty()) return emptyList()
    val result = mutableListOf<List<RenderToken>>()
    var current = mutableListOf<RenderToken>()
    for (token in tokens) {
        if (token.kind == RenderTokenKind.LINE_BREAK) {
            result += current
            current = mutableListOf()
        } else {
            current += token
        }
    }
    if (current.isNotEmpty()) result += current
    return result
}

/** Human-readable byte size formatting. */
internal fun chunkFormatBytes(size: Long): String = when {
    size < 1024 -> "${size}B"
    size < 1024 * 1024 -> "${size / 1024}KB"
    else -> "${size / (1024 * 1024)}MB"
}
