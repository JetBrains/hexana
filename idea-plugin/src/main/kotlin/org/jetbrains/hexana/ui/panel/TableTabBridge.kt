package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import com.intellij.icons.AllIcons
import androidx.compose.ui.graphics.Color
import org.jetbrains.hexana.HexHighlightRange
import org.jetbrains.hexana.HexViewStateHolder
import org.jetbrains.hexana.shared.RowActionKind
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.HexRange
import org.jetbrains.hexana.shared.HexRangeRole
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.PredefinedFilter
import org.jetbrains.hexana.shared.RowSelectionData
import org.jetbrains.hexana.shared.RowTint
import org.jetbrains.hexana.shared.TableTabChildRows
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.ui.HexanaTheme
import org.jetbrains.hexana.ui.SCROLLBAR_GUTTER
import org.jetbrains.hexana.ui.components.Table
import org.jetbrains.hexana.ui.components.TableCellValue
import org.jetbrains.hexana.ui.components.TableColumn
import org.jetbrains.hexana.ui.components.measureWidthMonospace
import org.jetbrains.hexana.ui.scrollbarStyle
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Link
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.component.TabData
import org.jetbrains.jewel.ui.component.TabStrip
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import org.jetbrains.jewel.ui.theme.defaultTabStyle
import java.awt.Cursor

/**
 * Converts a [TableTabDescriptor] into a [Panel] by bridging the UI-free
 * abstraction to the Compose-based [Table] component.
 */
internal fun TableTabDescriptor.toPanel(
    state: HexViewStateHolder,
    searchBarLeading: (@Composable () -> Unit)? = null,
): Panel {
    val descriptor = this
    return Panel(descriptor.name) {
        TableTabContent(descriptor, state, searchBarLeading)
    }
}

/**
 * Converts a [GroupedTableTabDescriptor] into a [Panel] that renders an
 * inner tab strip switching between the contained table tabs.
 */
internal fun GroupedTableTabDescriptor.toPanel(state: HexViewStateHolder): Panel? {
    val grouped = this
    // Skip the entire group when there are no inner tabs and no emptyMessage.
    if (grouped.innerTabs.isEmpty() && grouped.emptyMessage == null) return null
    // When there are no inner tabs but an emptyMessage is set, show it.
    if (grouped.innerTabs.isEmpty()) {
        return Panel(grouped.name) {
            Text(grouped.emptyMessage ?: "")
        }
    }
    // When there is exactly one inner tab, render its content directly
    // without a sub-tab header, using a combined "Group: Sub" name.
    if (grouped.innerTabs.size == 1) {
        val single = grouped.innerTabs.single()
        return Panel("${grouped.name}: ${single.name}") {
            TableTabContent(single, state)
        }
    }
    return Panel(grouped.name) {
        GroupedTableTabContent(grouped, state)
    }
}

@Composable
private fun GroupedTableTabContent(
    grouped: GroupedTableTabDescriptor,
    state: HexViewStateHolder,
) {
    val innerTabs = grouped.innerTabs
    if (innerTabs.isEmpty()) return

    var selectedIndex by remember(grouped) { mutableStateOf(0) }

    Column(modifier = Modifier.fillMaxSize()) {
        TabStrip(
            tabs = innerTabs.mapIndexed { index, tab ->
                TabData.Default(
                    selected = index == selectedIndex,
                    content = { Text(tab.name) },
                    onClick = { selectedIndex = index },
                    closable = false,
                )
            },
            style = JewelTheme.defaultTabStyle,
        )
        val currentTab = innerTabs.getOrNull(selectedIndex) ?: return
        TableTabContent(currentTab, state)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TableTabContent(
    descriptor: TableTabDescriptor,
    state: HexViewStateHolder,
    searchBarLeading: (@Composable () -> Unit)? = null,
) {
    // --- Predefined filter state ---
    val filters = descriptor.predefinedFilters
    // null means "Show all", 0..n-1 selects a predefined filter
    var selectedFilterIndex: Int? by remember(descriptor) {
        mutableStateOf(if (filters.isNotEmpty() && !descriptor.defaultFilterShowAll) 0 else null)
    }
    val activeFilter: PredefinedFilter? = selectedFilterIndex?.let { filters.getOrNull(it) }

    val filterDropdown: (@Composable () -> Unit)? = if (filters.isNotEmpty()) {
        {
            FilterDropdown(
                filters = filters,
                selectedIndex = selectedFilterIndex,
                onSelected = { selectedFilterIndex = it },
            )
        }
    } else null

    val combinedLeading: (@Composable () -> Unit)? = when {
        filterDropdown != null && searchBarLeading != null -> {
            { filterDropdown(); searchBarLeading() }
        }
        filterDropdown != null -> filterDropdown
        else -> searchBarLeading
    }

    val hasPrologue = descriptor.prologueText != null || descriptor.prologueActions.isNotEmpty()
    if (hasPrologue || (descriptor.rowCount == 0 && descriptor.emptyMessage != null)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (hasPrologue) {
                // A column, not a row: prologue text is a wrapping paragraph, and Compose
                // Text cannot carry an inline link without an AnnotatedString. The link on
                // its own line matches the paragraph-then-action shape used elsewhere.
                Column(modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)) {
                    descriptor.prologueText?.let {
                        if ('\n' in it) ScrollablePrologueText(it) else Text(it, fontSize = 13.sp)
                    }
                    for (prologueAction in descriptor.prologueActions) {
                        Link(prologueAction.label, onClick = prologueAction.action)
                    }
                }
            }
            if (descriptor.rowCount == 0) {
                descriptor.emptyMessage?.let { Text(it) }
                return
            }
            TableTabTable(descriptor, state, combinedLeading, activeFilter) { selectedFilterIndex = null }
        }
        return
    }

    if (descriptor.rowCount == 0 && !descriptor.alwaysShowSearch) return

    TableTabTable(descriptor, state, combinedLeading, activeFilter) { selectedFilterIndex = null }
}

private val MAX_PROLOGUE_TEXT_HEIGHT = 160.dp

/** How far one press of an arrow key scrolls the prologue text; about one line. */
private val PROLOGUE_SCROLL_STEP = 18.dp

/**
 * Prologue text of several lines. It grows up to [MAX_PROLOGUE_TEXT_HEIGHT], then scrolls and
 * becomes a tab stop, so that a long text neither pushes the table away nor needs a mouse.
 */
@Composable
private fun ScrollablePrologueText(text: String) {
    val scrollState = rememberScrollState()
    // maxValue is Int.MAX_VALUE until the first measurement.
    val overflows = scrollState.maxValue in 1 until Int.MAX_VALUE
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val scrollStep = with(LocalDensity.current) { PROLOGUE_SCROLL_STEP.toPx() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = MAX_PROLOGUE_TEXT_HEIGHT)
            .then(
                if (overflows && focused) Modifier.border(1.dp, JewelTheme.globalColors.outlines.focused) else Modifier
            )
            // verticalScroll handles the wheel only, not keys.
            .onKeyEvent { event ->
                if (!overflows || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return@onKeyEvent false
                val delta = when (event.key) {
                    Key.DirectionUp -> -scrollStep
                    Key.DirectionDown -> scrollStep
                    Key.PageUp -> -scrollState.viewportSize.toFloat()
                    Key.PageDown -> scrollState.viewportSize.toFloat()
                    Key.MoveHome -> -scrollState.value.toFloat()
                    Key.MoveEnd -> (scrollState.maxValue - scrollState.value).toFloat()
                    else -> return@onKeyEvent false
                }
                scrollState.dispatchRawDelta(delta)
                true
            }
            .focusable(enabled = overflows, interactionSource = interactionSource)
            // Keeps the text clear of the focus border; constant, so that focus does not move the text.
            .padding(horizontal = 3.dp, vertical = 2.dp),
    ) {
        Text(
            text,
            fontSize = 13.sp,
            // The gutter is reserved even without a scrollbar: if it came and went with the
            // scrollbar, it would change the wrapping that decides whether there is one.
            modifier = Modifier.verticalScroll(scrollState).padding(end = SCROLLBAR_GUTTER),
        )
        if (overflows) {
            // Sized by the text: a scrollbar filling the height itself would stretch the outer box.
            Box(modifier = Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    style = scrollbarStyle(),
                )
            }
        }
    }
}

/**
 * Renders a dropdown for selecting a predefined row filter.
 */
@Composable
private fun FilterDropdown(
    filters: List<PredefinedFilter>,
    selectedIndex: Int?,
    onSelected: (Int?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val label = if (selectedIndex != null) filters.getOrNull(selectedIndex)?.label ?: "Show all" else "Show all"

    val borderColor = JewelTheme.globalColors.borders.normal
    val shape = RoundedCornerShape(4.dp)

    val textMeasurer = rememberTextMeasurer()
    val textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    val longestLabel = remember(filters) {
        val allLabels = filters.map { it.label } + "Show all"
        allLabels.maxByOrNull { it.length } ?: "Show all"
    }
    val dropdownWidth = remember(longestLabel, textMeasurer) {
        val measured = textMeasurer.measure("$longestLabel ▾", textStyle)
        measured.size.width
    }

    Box {
        Box(
            modifier = Modifier
                .height(30.dp)
                .width(with(androidx.compose.ui.platform.LocalDensity.current) { dropdownWidth.toDp() } + 16.dp + 2.dp)
                .border(1.dp, borderColor, shape)
                .clickable { expanded = !expanded }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                "$label ▾",
                style = textStyle,
            )
        }
        if (expanded) {
            Popup(
                alignment = Alignment.TopStart,
                onDismissRequest = { expanded = false },
            ) {
                val allItems = filters + null // null represents "Show all"
                Column(
                    modifier = Modifier
                        .width(IntrinsicSize.Max)
                        .background(JewelTheme.globalColors.panelBackground, shape)
                        .border(1.dp, borderColor, shape)
                        .padding(4.dp),
                ) {
                    allItems.forEachIndexed { idx, filter ->
                        if (idx > 0) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp)
                                    .height(1.dp)
                                    .background(borderColor)
                            )
                        }
                        Text(
                            filter?.label ?: "Show all",
                            modifier = Modifier
                                .clickable {
                                    onSelected(if (filter != null) filters.indexOf(filter) else null)
                                    expanded = false
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TableTabTable(
    descriptor: TableTabDescriptor,
    state: HexViewStateHolder,
    searchBarLeading: (@Composable () -> Unit)? = null,
    activeFilter: PredefinedFilter? = null,
    /** Switches the predefined filter to "Show all". */
    onShowAll: () -> Unit = {},
) {
    if (descriptor.childrenProvider != null) {
        TreeTableTabTable(descriptor, state, activeFilter, onShowAll)
        return
    }

    // Pre-filter row indices when a predefined filter is active.
    val filteredIndices = remember(descriptor, activeFilter) {
        if (activeFilter != null) {
            (0 until descriptor.rowCount).filter { activeFilter.predicate(it) }
        } else null
    }
    val effectiveRowCount = filteredIndices?.size ?: descriptor.rowCount
    // Maps a filtered index back to the original row index.
    val toOriginal: (Int) -> Int = if (filteredIndices != null) {
        { filteredIndices[it] }
    } else {
        { it }
    }

    val textMeasurer = rememberTextMeasurer()

    val columnLayouts = descriptor.columns.map { col ->
        col.widthBehavior.toColumnLayout(
            textMeasurer = textMeasurer,
            title = col.name,
            rowCount = descriptor.rowCount,
            cellProvider = col.cellProvider,
        )
    }

    val rowTintColor = rowTintColors()

    val columns = remember(descriptor, columnLayouts, filteredIndices, rowTintColor) {
        descriptor.columns.mapIndexed { i, col ->
            TableColumn(
                title = col.name,
                modifier = columnLayouts[i].modifier,
                width = columnLayouts[i].width,
                weight = columnLayouts[i].weight,
            ) { index ->
                val cell = col.cellProvider(toOriginal(index))
                TableCellValue(cell.value, cell.representation, cell.tooltip, cell.tint?.let(rowTintColor))
            }
        }
    }

    val actionColumnWidth = textMeasurer.measureWidthMonospace("__")

    // External "select row N" requests, e.g. from an APK's "Reveal in DEX". A
    // row the predefined filter hides switches it to "Show all" first; the
    // request is kept until the recomputed rows show it.
    var externalSelectedIndex by remember { mutableStateOf<Int?>(null) }
    val pendingRow by state.pendingTableRowSelection.collectAsState()
    LaunchedEffect(pendingRow, filteredIndices) {
        val request = pendingRow?.takeIf { it.tabName == descriptor.name } ?: return@LaunchedEffect
        val target = filteredIndices?.indexOf(request.rowIndex) ?: request.rowIndex
        if (target < 0 && activeFilter != null) {
            onShowAll()
            return@LaunchedEffect
        }
        if (target in 0 until effectiveRowCount) reselect(externalSelectedIndex, target) { externalSelectedIndex = it }
        state.pendingTableRowSelection.value = null
    }

    Table(
        columns = columns,
        dataCount = effectiveRowCount,
        rowColor = descriptor.rowTintProvider?.let { tint -> { id -> tint(toOriginal(id))?.let(rowTintColor) } } ?: { null },
        onTableFocusChanged = { focused -> state.isTableFocused = focused },
        onRowContextMenu = { rowIndex ->
            val origIndex = toOriginal(rowIndex)
            val staticItems = descriptor.contextMenuItems
                .filter { item -> item.isVisible(origIndex) }
                .map { item ->
                    ContextMenuItem(item.labelProvider(origIndex)) {
                        item.action(origIndex)
                    }
                }
            val dynamicItems = descriptor.dynamicContextMenuProvider?.invoke(origIndex)
                ?.map { entry -> ContextMenuItem(entry.label, entry.action) }
                ?: emptyList()
            staticItems + dynamicItems
        },
        actionColumn = descriptor.rowAction?.let { rowAction -> { index ->
            val origIndex = toOriginal(index)
            val tooltip = rowAction.tooltipProvider(origIndex)
            if (tooltip != null) {
                Tooltip(tooltip = { Text(tooltip) }) {
                    Icon(
                        rowActionIconKey(rowAction.kind),
                        contentDescription = rowAction.label,
                        iconClass = AllIcons::class.java,
                        modifier = Modifier.size(16.dp).clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            rowAction.action(origIndex)
                        },
                    )
                }
            }
        } },
        actionColumnWidth = actionColumnWidth,
        defaultSortColumn = descriptor.defaultSortColumn ?: -1,
        defaultSortAscending = descriptor.defaultSortAscending,
        onRow = { rowIndex ->
            val origIndex = toOriginal(rowIndex)
            applyRowDetail(descriptor, origIndex, state)
            val clickAction = descriptor.rowClickAction
            if (clickAction != null) {
                clickAction(origIndex)
            } else {
                val highlightProvider = descriptor.rowHighlightRangesProvider
                if (highlightProvider != null) {
                    applyHighlightRanges(highlightProvider(origIndex), state)
                } else {
                    val selection = descriptor.rowSelectionProvider(origIndex) ?: return@Table
                    state.scrollHexViewTo(selection.offset, selection.size)
                }
            }
        },
        onRowDoubleClick = descriptor.rowDoubleClickAction?.let { action -> { rowIndex -> action(toOriginal(rowIndex)) } },
        alwaysShowSearch = descriptor.alwaysShowSearch,
        searchPlaceholder = descriptor.searchPlaceholder,
        searchBarLeading = searchBarLeading,
        showIdColumn = descriptor.showIdColumn,
        externalSelectedIndex = externalSelectedIndex,
    )
}

/**
 * A flattened row in a tree table. Each visible row (including nested children)
 * is represented as one [FlatRow] with its nesting [depth], the [columns] to
 * read cell values from, and tree-expansion metadata.
 */
private class FlatRow(
    val depth: Int,
    val index: Int,
    val columns: List<ColumnDescriptor>,
    val hasChildren: Boolean,
    val isExpanded: Boolean,
    val rowSelectionProvider: (Int) -> RowSelectionData?,
    /** Stable path from root used as the key in the expanded-set. */
    val treePath: List<Int>,
)

/**
 * Builds the list of currently visible [FlatRow]s by walking the tree
 * depth-first, expanding only nodes whose path is in [expandedPaths].
 */
private fun flattenTree(
    descriptor: TableTabDescriptor,
    expandedPaths: Set<List<Int>>,
    sortColumnIndex: Int = -1,
    sortAscending: Boolean = true,
    searchQuery: String = "",
    activeFilter: PredefinedFilter? = null,
): List<FlatRow> {
    val result = mutableListOf<FlatRow>()
    val lq = searchQuery.lowercase()
    val isSearching = lq.isNotEmpty()

    fun sortedIndices(rowCount: Int, columns: List<ColumnDescriptor>): List<Int> {
        val indices = (0 until rowCount).toMutableList()
        if (sortColumnIndex < 0 || sortColumnIndex >= columns.size) return indices
        val col = columns[sortColumnIndex]
        indices.sortWith { a, b ->
            val va = col.cellProvider(a).value
            val vb = col.cellProvider(b).value
            val cmp = when {
                va is Int && vb is Int -> va.compareTo(vb)
                va is String && vb is String -> va.compareTo(vb)
                else -> 0
            }
            if (sortAscending) cmp else -cmp
        }
        return indices
    }

    fun rowMatches(index: Int, columns: List<ColumnDescriptor>): Boolean {
        return columns.any { col ->
            col.cellProvider(index).representation.lowercase().contains(lq)
        }
    }

    fun subtreeMatches(
        index: Int,
        columns: List<ColumnDescriptor>,
        childrenProvider: ((Int) -> TableTabChildRows?)?,
    ): Boolean {
        if (rowMatches(index, columns)) return true
        val children = childrenProvider?.invoke(index) ?: return false
        if (children.rowCount == 0) return false
        return (0 until children.rowCount).any { childIdx ->
            subtreeMatches(childIdx, children.columns, children.childrenProvider)
        }
    }

    fun addLevel(
        rowCount: Int,
        columns: List<ColumnDescriptor>,
        childrenProvider: ((Int) -> TableTabChildRows?)?,
        rowSelectionProvider: (Int) -> RowSelectionData?,
        depth: Int,
        parentPath: List<Int>,
    ) {
        val order = sortedIndices(rowCount, columns)
        for (i in order) {
            if (depth == 0 && activeFilter != null && !activeFilter.predicate(i)) continue
            if (isSearching && !subtreeMatches(i, columns, childrenProvider)) continue
            val path = parentPath + i
            val children = childrenProvider?.invoke(i)
            val hasChildren = children != null && children.rowCount > 0
            val isExpanded = hasChildren && (path in expandedPaths ||
                (isSearching && !rowMatches(i, columns)))
            result += FlatRow(depth, i, columns, hasChildren, isExpanded, rowSelectionProvider, path)
            if (isExpanded && children != null) {
                addLevel(
                    children.rowCount, children.columns, children.childrenProvider,
                    children.rowSelectionProvider, depth + 1, path,
                )
            }
        }
    }

    addLevel(
        descriptor.rowCount, descriptor.columns, descriptor.childrenProvider,
        descriptor.rowSelectionProvider, 0, emptyList(),
    )
    return result
}

/**
 * Points a [Table]'s `externalSelectedIndex` at [target]. The table reacts to changes only, so
 * a repeat request for the row it already holds — the user scrolled away from a revealed class
 * and reveals it again — first clears the index for a frame.
 */
private suspend fun reselect(current: Int?, target: Int, set: (Int?) -> Unit) {
    if (current == target) {
        set(null)
        withFrameNanos { }
    }
    set(target)
}

private const val DEFAULT_TREEMAP_FRACTION = 0.35f
private const val MIN_TREEMAP_FRACTION = 0.15f
private const val MAX_TREEMAP_FRACTION = 0.6f
private const val INDENT_CHARS = 4
private const val CHEVRON_RIGHT = "\u25B6 "
private const val CHEVRON_DOWN = "\u25BC "
private const val CHEVRON_PLACEHOLDER = "  "

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TreeTableTabTable(
    descriptor: TableTabDescriptor,
    state: HexViewStateHolder,
    activeFilter: PredefinedFilter? = null,
    onShowAll: () -> Unit = {},
) {
    val expandedPaths = remember(descriptor) { mutableStateListOf<List<Int>>() }
    var sortColumnIndex by remember { mutableStateOf(descriptor.defaultSortColumn ?: -1) }
    var sortAscending by remember { mutableStateOf(descriptor.defaultSortAscending) }
    var searchQuery by remember(descriptor) { mutableStateOf("") }
    var externalSelectedIndex by remember { mutableStateOf<Int?>(null) }
    var searchResetRequest by remember(descriptor) { mutableStateOf(0) }
    val flatRows = remember(descriptor, expandedPaths.toList(), sortColumnIndex, sortAscending, searchQuery, activeFilter) {
        flattenTree(descriptor, expandedPaths.toSet(), sortColumnIndex, sortAscending, searchQuery, activeFilter)
    }

    val textMeasurer = rememberTextMeasurer()

    val columnLayouts = descriptor.columns.map { col ->
        col.widthBehavior.toColumnLayout(
            textMeasurer = textMeasurer,
            title = col.name,
            rowCount = descriptor.rowCount,
            cellProvider = col.cellProvider,
        )
    }

    val rowTintColor = rowTintColors()

    val columns = remember(descriptor, flatRows, columnLayouts, rowTintColor) {
        descriptor.columns.mapIndexed { colIndex, col ->
            val layout = columnLayouts[colIndex]
            TableColumn(
                title = col.name,
                modifier = layout.modifier,
                width = layout.width,
                weight = layout.weight,
            ) { flatIndex ->
                val row = flatRows[flatIndex]
                val cell = row.columns[colIndex].cellProvider(row.index)
                if (colIndex == 0) {
                    val indent = " ".repeat(row.depth * INDENT_CHARS)
                    val chevron = when {
                        row.hasChildren && row.isExpanded -> CHEVRON_DOWN
                        row.hasChildren -> CHEVRON_RIGHT
                        else -> CHEVRON_PLACEHOLDER
                    }
                    TableCellValue(cell.value, indent + chevron + cell.representation, cell.tooltip, cell.tint?.let(rowTintColor))
                } else {
                    TableCellValue(cell.value, cell.representation, cell.tooltip, cell.tint?.let(rowTintColor))
                }
            }
        }
    }

    val actionColumnWidth = textMeasurer.measureWidthMonospace("__")

    val onRowSelect: (Int) -> Unit = { flatIndex ->
        val row = flatRows[flatIndex]
        if (row.depth == 0) applyRowDetail(descriptor, row.index, state)
        val highlightProvider = descriptor.rowHighlightRangesProvider
        if (highlightProvider != null && row.depth == 0) {
            applyHighlightRanges(highlightProvider(row.index), state)
        } else {
            val selection = row.rowSelectionProvider(row.index)
            if (selection != null) {
                state.scrollHexViewTo(selection.offset, selection.size)
            }
        }
    }

    val onRow: (Int) -> Unit = { flatIndex ->
        val row = flatRows[flatIndex]
        if (row.depth == 0) applyRowDetail(descriptor, row.index, state)
        if (row.hasChildren) {
            if (row.isExpanded) {
                expandedPaths.remove(row.treePath)
            } else {
                expandedPaths.add(row.treePath)
            }
        } else {
            val highlightProvider = descriptor.rowHighlightRangesProvider
            if (highlightProvider != null && row.depth == 0) {
                applyHighlightRanges(highlightProvider(row.index), state)
            } else {
                val selection = row.rowSelectionProvider(row.index)
                if (selection != null) {
                    state.scrollHexViewTo(selection.offset, selection.size)
                }
            }
        }
    }

    // External "select row N" requests, e.g. from an APK's "Reveal in DEX".
    // N is a top-level descriptor row; it is selected wherever sorting put it.
    // A row the search or the predefined filter hides clears them first; the
    // request is kept until the recomputed rows show it.
    val pendingRow by state.pendingTableRowSelection.collectAsState()
    LaunchedEffect(pendingRow, flatRows) {
        val request = pendingRow?.takeIf { it.tabName == descriptor.name } ?: return@LaunchedEffect
        val target = flatRows.indexOfFirst { it.depth == 0 && it.index == request.rowIndex }
        if (target < 0 && (searchQuery.isNotEmpty() || activeFilter != null)) {
            // The table owns the search field and reports the cleared query back.
            if (searchQuery.isNotEmpty()) searchResetRequest++
            onShowAll()
            return@LaunchedEffect
        }
        // The table selects it like a keyboard pick, onRowSelect included.
        if (target >= 0) reselect(externalSelectedIndex, target) { externalSelectedIndex = it }
        state.pendingTableRowSelection.value = null
    }

    // The descriptor's menu items are indexed by top-level row, so only
    // top-level rows get them; child rows have no index of their own there.
    val onRowContextMenu: (Int) -> List<ContextMenuItem> = { flatIndex ->
        val row = flatRows.getOrNull(flatIndex)
        if (row == null || row.depth != 0) {
            emptyList()
        } else {
            val staticItems = descriptor.contextMenuItems
                .filter { item -> item.isVisible(row.index) }
                .map { item ->
                    ContextMenuItem(item.labelProvider(row.index)) {
                        item.action(row.index)
                    }
                }
            val dynamicItems = descriptor.dynamicContextMenuProvider?.invoke(row.index)
                ?.map { entry -> ContextMenuItem(entry.label, entry.action) }
                ?: emptyList()
            staticItems + dynamicItems
        }
    }

    val treemapData = descriptor.treemapData
    if (treemapData != null) {
        var treemapFraction by remember { mutableFloatStateOf(DEFAULT_TREEMAP_FRACTION) }
        var containerWidthPx by remember { mutableFloatStateOf(0f) }
        Row(modifier = Modifier.fillMaxSize().onSizeChanged { containerWidthPx = it.width.toFloat() }) {
            Box(modifier = Modifier.weight(1f - treemapFraction).fillMaxHeight()) {
                Table(
                    columns = columns,
                    dataCount = flatRows.size,
                    defaultSortColumn = sortColumnIndex,
                    defaultSortAscending = sortAscending,
                    showIdColumn = false,
                    alwaysShowSearch = descriptor.alwaysShowSearch,
                    searchPlaceholder = descriptor.searchPlaceholder,
                    onTableFocusChanged = { focused -> state.isTableFocused = focused },
                    onSearchChanged = { query -> searchQuery = query },
                    onSortChanged = { colIdx, asc ->
                        sortColumnIndex = colIdx
                        sortAscending = asc
                    },
                    onRowSelect = onRowSelect,
                    onRow = onRow,
                    onRowContextMenu = onRowContextMenu,
                    externalSelectedIndex = externalSelectedIndex,
                    searchResetRequest = searchResetRequest,
                )
            }
            VerticalDraggableDivider(
                onDrag = { deltaX ->
                    if (containerWidthPx > 0) {
                        treemapFraction = (treemapFraction - deltaX / containerWidthPx)
                            .coerceIn(MIN_TREEMAP_FRACTION, MAX_TREEMAP_FRACTION)
                    }
                }
            )
            Box(modifier = Modifier.weight(treemapFraction).fillMaxHeight().padding(start = 4.dp)) {
                SizeTreemap(
                    treemapData = treemapData,
                    onNodeClicked = { treePath ->
                        if (treePath.isEmpty()) return@SizeTreemap
                        // Expand all ancestor paths so the target row is visible.
                        for (i in 1..treePath.size) {
                            val ancestorPath = treePath.subList(0, i)
                            if (ancestorPath !in expandedPaths) {
                                expandedPaths.add(ancestorPath)
                            }
                        }
                        // Find and select the row matching the clicked treePath.
                        val updatedRows = flattenTree(descriptor, expandedPaths.toSet(), sortColumnIndex, sortAscending, searchQuery, activeFilter)
                        val targetIndex = updatedRows.indexOfFirst { it.treePath == treePath }
                        // The table selects it, and its onRowSelect scrolls the hex view.
                        if (targetIndex >= 0) externalSelectedIndex = targetIndex
                    },
                )
            }
        }
    } else {
        Table(
            columns = columns,
            dataCount = flatRows.size,
            defaultSortColumn = sortColumnIndex,
            defaultSortAscending = sortAscending,
            showIdColumn = false,
            alwaysShowSearch = descriptor.alwaysShowSearch,
            searchPlaceholder = descriptor.searchPlaceholder,
            onTableFocusChanged = { focused -> state.isTableFocused = focused },
            onSearchChanged = { query -> searchQuery = query },
            onSortChanged = { colIdx, asc ->
                sortColumnIndex = colIdx
                sortAscending = asc
            },
            onRowSelect = onRowSelect,
            onRow = onRow,
            onRowContextMenu = onRowContextMenu,
            externalSelectedIndex = externalSelectedIndex,
            searchResetRequest = searchResetRequest,
        )
    }
}

@Composable
internal fun ColumnWidth.toColumnLayout(
    textMeasurer: TextMeasurer,
    title: String,
    rowCount: Int,
    cellProvider: (Int) -> CellValue<*>,
): ColumnLayout = when (this) {
    is ColumnWidth.Fill -> ColumnLayout(weight = fraction)
    is ColumnWidth.Measured -> ColumnLayout(
        width = textMeasurer.measureWidthMonospace(widestSample(title, sample)),
    )
    is ColumnWidth.MeasuredMin -> ColumnLayout(
        width = textMeasurer.measureWidthMonospace(
            widestSample(title, sample, rowCount, cellProvider),
        ),
    )
}

internal data class ColumnLayout(
    val modifier: Modifier = Modifier,
    val width: Dp? = null,
    val weight: Float? = null,
)

internal fun widestSample(
    title: String,
    sample: String,
    rowCount: Int = 0,
    cellProvider: ((Int) -> CellValue<*>)? = null,
): String {
    var widest = "$title ▾"

    fun consider(value: String) {
        val boundedValue = value.take(MAX_MEASURED_COLUMN_CHARS)
        if (boundedValue.length > widest.length) {
            widest = boundedValue
        }
    }

    consider(sample)

    if (cellProvider != null) {
        repeat(rowCount) { index ->
            consider(cellProvider(index).representation)
        }
    }

    return widest
}

internal const val MAX_MEASURED_COLUMN_CHARS = 80

// Multi-range highlight colors (mirrors JitFileEditorView's SymRangeColor / BciHighlightColor).
private val HexRangePrimaryColor = Color(0x223B82F6)
private val HexRangeSecondaryColor = Color(0x553B82F6)

/** Resolves [RowTint]s to the theme's diff colours; read once per composition. */
@Composable
private fun rowTintColors(): (RowTint) -> Color {
    val added = HexanaTheme.diffAddedColor
    val removed = HexanaTheme.diffRemovedColor
    val modified = HexanaTheme.diffModifiedColor
    val moved = HexanaTheme.diffMovedColor
    val warning = HexanaTheme.warningTintColor
    // Remembered so the column lists that capture it are not rebuilt on every recomposition.
    return remember(added, removed, modified, moved, warning) {
        { tint ->
            when (tint) {
                RowTint.Added -> added
                RowTint.Removed -> removed
                RowTint.Modified -> modified
                RowTint.Moved -> moved
                RowTint.Warning -> warning
            }
        }
    }
}

private fun colorFor(role: HexRangeRole): Color = when (role) {
    HexRangeRole.PRIMARY -> HexRangePrimaryColor
    HexRangeRole.SECONDARY -> HexRangeSecondaryColor
}

/**
 * Maps a [List<HexRange>] from a descriptor to [List<HexHighlightRange>] and
 * drives the hex view: highlights all spans and scrolls to the first, or
 * clears the highlight when the list is empty.
 */
@Composable
private fun VerticalDraggableDivider(onDrag: (deltaX: Float) -> Unit) {
    val dragHitAreaWidth = 8.dp
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .width(dragHitAreaWidth)
            .pointerHoverIcon(PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR)))
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { delta -> onDrag(delta) },
                startDragImmediately = true,
            )
            .background(Color.Transparent),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(1.dp)
                .background(JewelTheme.globalColors.borders.normal),
        )
    }
}

/**
 * Pushes the clicked row's out-of-file bytes to the hex view's detail panel,
 * opening it the first time a row has any. A tab without a
 * [TableTabDescriptor.rowDetailProvider] leaves the panel untouched, so
 * clicking around elsewhere never disturbs what is on show. A row that has no
 * detail clears the bytes but keeps the panel open: it says so, rather than
 * flickering shut or leaving the previous row's plaintext up.
 */
/** Maps a UI-free [RowActionKind] to the platform icon that stands for it. */
private fun rowActionIconKey(kind: RowActionKind): IconKey = when (kind) {
    RowActionKind.Run -> AllIconsKeys.Actions.Execute
    // The Documentation tool window's icon: the action opens the row's docs in a browser.
    RowActionKind.Documentation -> AllIconsKeys.Toolwindows.Documentation
}

private fun applyRowDetail(descriptor: TableTabDescriptor, origIndex: Int, state: HexViewStateHolder) {
    val provider = descriptor.rowDetailProvider ?: return
    val detail = provider(origIndex)
    state.setRowDetail(detail)
    if (detail != null) state.setShowRowDetail(true)
}

private fun applyHighlightRanges(ranges: List<HexRange>, state: HexViewStateHolder) {
    if (ranges.isEmpty()) {
        state.clearHighlightRanges()
        return
    }
    state.setHighlightRanges(ranges.map { r -> HexHighlightRange(r.offset, r.size, colorFor(r.role)) })
    state.scrollHexViewTo(ranges.first().offset)
}
