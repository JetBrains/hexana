package org.jetbrains.hexana.vscode

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.jetbrains.compose.web.css.DisplayStyle
import org.jetbrains.compose.web.css.display
import org.jetbrains.compose.web.css.height
import org.jetbrains.compose.web.css.percent
import org.jetbrains.compose.web.css.width
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.GenericBinaryProvider
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.RowSelectionData
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.remote.TableWire

/** The toolbar badge of a document served by the language server (its tooltip is the UX copy). */
private val LANGUAGE_SERVER_BADGE = ToolbarModeBadge(
    text = "Language server",
    tooltip = "Parsed by the Hexana language server (preview). Read-only: hex view and plain tables only, without WAT, " +
        "disassembly, DWARF, Run, Debug or scripts. For the full viewer, turn off hexana.languageServer.enabled and " +
        "reopen the file.",
)

private const val READ_ONLY_NOTICE = "Read-only: files opened through the Hexana language server cannot be edited yet."

/**
 * The editor area of a document served by the Hexana language server: whatever [state] says, and the live editor
 * once the file is open. A new [loadGeneration] (each `load-remote`) builds a new [RemoteEditorModel] and drops the
 * old one's requests.
 *
 * @param onFirstContentShown called once per document when the first hex row has its bytes
 * @param onFirstTableShown called once per document when a table tab first shows rows
 * @param log where the editor writes lines worth keeping, such as a structure failure that has no UI
 */
@Composable
fun RemoteEditorScreen(
    state: RemoteEditorState,
    client: RemoteClient,
    loadGeneration: Int,
    onFirstContentShown: () -> Unit = {},
    onFirstTableShown: () -> Unit = {},
    log: (String) -> Unit = { console.warn("[Hexana] $it") },
) {
    when (val screen = state.screen) {
        RemoteScreen.Idle, RemoteScreen.BuiltIn -> Div({ classes("loading") }) { Text("Waiting for binary…") }
        is RemoteScreen.Loading -> RemoteLoading(screen)
        is RemoteScreen.Status -> RemoteStatus(screen.text, screen.actions.map { it.label to { state.perform(it) } })
        is RemoteScreen.Live -> key(loadGeneration) {
            val scope = rememberCoroutineScope()
            // The screen at the time of the load; an info bar added later does not rebuild the model.
            val model = remember { RemoteEditorModel(client, scope, screen, log) }
            RemoteEditorContent(
                model = model,
                live = screen,
                onTabSelected = state::onTabSelected,
                onHexTopOffset = state::onHexTopOffset,
                onFirstContentShown = onFirstContentShown,
                onFirstTableShown = onFirstTableShown,
            )
        }
    }
}

/**
 * The live editor of a remote document: [BinaryEditorContent] over [model]'s paged bytes, with the server's tabs as
 * its only tabs. [live] supplies the names and the info bar.
 */
@Composable
fun RemoteEditorContent(
    model: RemoteEditorModel,
    live: RemoteScreen.Live,
    onTabSelected: (String) -> Unit = {},
    onHexTopOffset: (Long) -> Unit = {},
    onFirstContentShown: () -> Unit = {},
    onFirstTableShown: () -> Unit = {},
) {
    LaunchedEffect(model) { model.start() }
    // Holds none of the file: the hex view reads model.hexBytes, the tabs come from the server.
    val provider = remember(model) { GenericBinaryProvider(ByteArray(0).toCommonByteBuffer()) }
    var tableShown by remember(model) { mutableStateOf(false) }
    val reportTable = {
        if (!tableShown) {
            tableShown = true
            onFirstTableShown()
        }
    }
    val strip = model.tabs.strip
    val panelVisible = model.panelVisible
    val extraTabs = remember(strip, panelVisible) {
        when {
            // An empty tab list hides the panel; the hex view keeps its place and focus.
            !panelVisible -> emptyList()
            // Nothing to list but a structure failure to show: one tab, so the strip itself stays hidden.
            strip.isEmpty() -> listOf(PanelTab(REMOTE_PANEL_BODY_TAB) { _ -> RemotePanelBody(model) })
            else -> strip.map { entry ->
                if (entry.isStatusItem) {
                    PanelTab(
                        entry.title,
                        id = entry.id,
                        statusItem = true,
                        onStatusActivate = if (entry.focusable) {{ model.tabs.retry(entry.id) }} else null,
                    ) { _ -> RemotePanelBody(model) }
                } else {
                    PanelTab(entry.title, id = entry.id) { selection -> RemoteTabBody(model, entry, selection, reportTable) }
                }
            }
        }
    }
    // With no tab selected, the panel shows its body through the first status item (or the body tab).
    val activeTab = model.tabs.selectedId ?: extraTabs.firstOrNull { it.statusItem }?.id ?: extraTabs.firstOrNull()?.id ?: ""
    Div({
        style {
            display(DisplayStyle.Flex)
            property("flex-direction", "column")
            width(100.percent)
            height(100.percent)
        }
    }) {
        live.infoBar?.let { text ->
            Div({
                attr("role", "status")
                attr("aria-live", "polite")
                style {
                    property("padding", "4px 12px")
                    property("font-size", "12px")
                    property("color", "var(--vscode-editorInfo-foreground)")
                    property("background", "var(--vscode-editorWidget-background)")
                }
            }) { Text("\u2139 $text") }
        }
        Div({ style { property("flex", "1 1 0"); property("min-height", "0") } }) {
            BinaryEditorContent(
                fileName = live.fileName,
                filePath = live.filePath,
                provider = provider,
                extraTabs = extraTabs,
                initialStructureRanges = if (model.overlayEnabled) model.structureRanges else emptyList(),
                fileTypeLabelOverride = model.fileTypeLabelOverride,
                initialActiveTab = activeTab,
                partialFileSize = model.partialFileSize,
                hexBytes = model.hexBytes,
                // No partial-load note while the structure is unknown or failed, only for a real prefix answer.
                coverageOverride = if (model.showPartialLoadNote) model.coverageOverride else ParseCoverage.WholeFile,
                onSearchFile = model::onSearchFile,
                includeProviderTabs = model.includeProviderTabs,
                modeBadge = LANGUAGE_SERVER_BADGE,
                editingDisabledNoticeOverride = READ_ONLY_NOTICE,
                onActiveTabChanged = { id ->
                    model.tabs.select(id)
                    onTabSelected(id)
                },
                initialHexTopOffset = model.initialHexTop,
                onHexTopOffsetChange = onHexTopOffset,
                onFirstContentShown = onFirstContentShown,
            )
        }
    }
}

/** The body of one tab of the strip, by its state. */
@Composable
private fun RemoteTabBody(model: RemoteEditorModel, entry: RemoteTabEntry, selection: HexSelectionState, onRows: () -> Unit) {
    if (entry.id == REMOTE_SECTIONS_TAB && model.structureTab) {
        val body = model.sectionsBody
        if (body != null && body == model.structureMessage) {
            RemoteStatus(body, listOf("Retry" to { model.retryStructure() }))
        } else if (body != null) {
            LoadingIndicator(body)
        } else {
            val descriptor = remember(model.structureRanges) { structureRangesTable(model) }
            TableTabContent(descriptor, selection)
        }
        return
    }
    when (entry.status) {
        RemoteTabStatus.Resolving -> LoadingIndicator(entry.bodyText ?: "")
        RemoteTabStatus.Failed -> RemoteStatus(entry.bodyText ?: "", listOf("Retry" to { model.tabs.retry(entry.id) }))
        RemoteTabStatus.Resolved -> {
            val info = entry.info ?: return
            val inner = (info["group"] as? JsonArray)?.map { it.jsonObject }
            when {
                inner == null -> RemoteTable(model, info, selection, onRows)
                inner.isEmpty() -> Div({ classes("empty-hint") }) { Text((info["emptyMessage"] as? JsonPrimitive)?.content ?: "") }
                inner.size == 1 -> RemoteTable(model, inner.single(), selection, onRows)
                else -> RemoteGroup(model, inner, selection, onRows)
            }
        }
    }
}

/** The id of the single tab that carries the panel body when the strip is empty but a structure failure must show. */
private const val REMOTE_PANEL_BODY_TAB = "remote-panel-body"

/**
 * The panel body while no tab is selected ([RemoteEditorModel.panelBody]): `Preparing tabs…` with its slow line, or a
 * failure with Retry (the structure, or the tab list / provider item that failed).
 */
@Composable
private fun RemotePanelBody(model: RemoteEditorModel) {
    val body = model.panelBody ?: return
    if (!model.panelBodyHasRetry) {
        Div({ attr("role", "status") }) {
            LoadingIndicator(body)
            model.tabs.panelBodySlowText?.let { Div({ style { property("opacity", "0.6"); property("font-size", "12px") } }) { Text(it) } }
        }
        return
    }
    val retry: () -> Unit = if (body == model.structureMessage) {
        { model.retryStructure() }
    } else {
        { model.tabs.strip.firstOrNull { it.isStatusItem && it.status == RemoteTabStatus.Failed }?.let { model.tabs.retry(it.id) } }
    }
    RemoteStatus(body, listOf("Retry" to retry))
}

/** A group with several inner tabs: an inner strip, as `GroupedTableTabContent` draws it. */
@Composable
private fun RemoteGroup(model: RemoteEditorModel, inner: List<JsonObject>, selection: HexSelectionState, onRows: () -> Unit) {
    var selected by remember(inner) { mutableStateOf(0) }
    Div({
        style {
            display(DisplayStyle.Flex)
            property("border-bottom", "1px solid var(--hexana-border, #333)")
            property("margin-bottom", "8px")
        }
    }) {
        inner.forEachIndexed { index, tab ->
            val active = index == selected
            Div({
                style {
                    property("padding", "4px 12px")
                    property("cursor", "pointer")
                    property("font-size", "12px")
                    property("border-bottom", if (active) "2px solid var(--vscode-focusBorder, #007FD4)" else "2px solid transparent")
                }
                onClick { selected = index }
            }) { Text((tab["title"] as? JsonPrimitive)?.content ?: "") }
        }
    }
    inner.getOrNull(selected)?.let { key(it["id"].toString()) { RemoteTable(model, it, selection, onRows) } }
}

/** The rows of one resolved tab, loaded page by page while they are shown. */
@Composable
private fun RemoteTable(model: RemoteEditorModel, info: JsonObject, selection: HexSelectionState, onRows: () -> Unit) {
    val loader = remember(info) { model.tableLoader(info) }
    LaunchedEffect(loader) { loader.start() }
    val body = loader.bodyText
    when (loader.status) {
        RemoteTableStatus.LoadingFirstPage -> LoadingIndicator(body ?: "")
        RemoteTableStatus.Failed -> RemoteStatus(body ?: "", listOf("Retry" to { loader.retry() }))
        else -> {
            SideEffect { onRows() }
            val rows = loader.rows
            val prologue = loader.prologue
            val descriptor = remember(info, rows, prologue) {
                val ownPrologue = (info["prologueText"] as? JsonPrimitive)?.content
                val shown = listOfNotNull(prologue, ownPrologue).joinToString("\n").ifEmpty { null }
                val withPrologue = if (shown == null) info else JsonObject(info + ("prologueText" to JsonPrimitive(shown)))
                TableWire.decodeTable(withPrologue, rows)
            }
            TableTabContent(descriptor, selection)
        }
    }
}

/** The fixed Sections tab: the structure ranges of `hexana/structure`, each row selecting its bytes. */
private fun structureRangesTable(model: RemoteEditorModel): TableTabDescriptor {
    val ranges = model.structureRanges
    return TableTabDescriptor(
        name = REMOTE_SECTIONS_TAB,
        columns = listOf(
            ColumnDescriptor("Name", ColumnWidth.Fill()) { i -> CellValue(ranges[i].label) },
            ColumnDescriptor("Offset", ColumnWidth.Measured("0x0000000000")) { i ->
                CellValue(ranges[i].offset, "0x" + ranges[i].offset.toString(16).padStart(8, '0'))
            },
            ColumnDescriptor("Size", ColumnWidth.Measured("0000000000")) { i -> CellValue(ranges[i].size) },
        ),
        rowCount = ranges.size,
        rowSelectionProvider = { i -> RowSelectionData(ranges[i].offset, ranges[i].size) },
        emptyMessage = "No structures found.",
    )
}

/** A centred loading line, with the slow line under it once the wait is long. */
@Composable
private fun RemoteLoading(screen: RemoteScreen.Loading) {
    Div({
        attr("role", "status")
        attr("aria-live", "polite")
        style {
            display(DisplayStyle.Flex)
            property("flex-direction", "column")
            property("align-items", "center")
            property("justify-content", "center")
            property("gap", "6px")
            height(100.percent)
        }
    }) {
        LoadingIndicator(screen.text)
        screen.slowText?.let { Div({ style { property("opacity", "0.6"); property("font-size", "12px") } }) { Text(it) } }
    }
}

/** A message with action buttons under it, in order, separated by `·`. */
@Composable
private fun RemoteStatus(text: String, actions: List<Pair<String, () -> Unit>>) {
    Div({ style { property("padding", "16px") } }) {
        Div({ style { property("margin-bottom", "8px") } }) { Text(text) }
        Div {
            actions.forEachIndexed { index, (label, action) ->
                if (index > 0) Text(" \u00B7 ")
                Button({
                    classes("hexana-link-button")
                    style {
                        property("background", "none")
                        property("border", "none")
                        property("padding", "0")
                        property("cursor", "pointer")
                        property("color", "var(--vscode-textLink-foreground, #3794ff)")
                        property("font", "inherit")
                    }
                    onClick { action() }
                }) { Text(label) }
            }
        }
    }
}
