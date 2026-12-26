package org.jetbrains.hexana.vscode

import org.jetbrains.hexana.shared.blazor.BlazorBundle
import org.jetbrains.hexana.shared.blazor.MonoAotReport
import org.jetbrains.hexana.shared.PROBLEMS_TAB_NAME
import org.jetbrains.hexana.shared.isPartialView
import org.jetbrains.hexana.shared.largeFileNotice
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.shared.partialViewNotice
import org.jetbrains.hexana.shared.inspections.BinaryProblem
import org.jetbrains.hexana.shared.inspections.InspectionContext
import org.jetbrains.hexana.shared.inspections.inspectBinary
import androidx.compose.runtime.*
import org.jetbrains.compose.web.css.*
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.dex.DexFileParser
import org.jetbrains.hexana.javabytecode.JavaClassFileParser
import org.jetbrains.hexana.providers.*
import org.jetbrains.hexana.pcap.SslKeyLog
import org.jetbrains.hexana.shared.features.RuntimeTargets
import org.jetbrains.hexana.shared.features.WasmFeatureCatalog
import org.jetbrains.hexana.shared.features.WasmRuntimeCompatibility
import org.jetbrains.hexana.shared.features.parseRuntimeTargets
import org.jetbrains.hexana.shared.features.serializeRuntimeTargets
import org.jetbrains.hexana.shared.features.serializeRuntimeTargetsSchema
import org.jetbrains.hexana.shared.features.FileAssociations
import org.jetbrains.hexana.shared.scripting.PROVIDER_ID_PLACEHOLDER
import org.jetbrains.hexana.shared.scripting.PROVIDER_NAME_PLACEHOLDER
import org.jetbrains.hexana.shared.scripting.ProviderRegistrationInfo
import org.jetbrains.hexana.shared.scripting.ScriptApiReference
import org.jetbrains.hexana.shared.scripting.providerScriptTemplate
import org.jetbrains.hexana.shared.features.parseFileAssociations
import org.jetbrains.hexana.shared.features.serializeFileAssociations
import org.jetbrains.hexana.shared.features.serializeFileAssociationsSchema

/**
 * Extracts nested module bytes from a parent binary at the given member index.
 *
 * Supports two parent formats:
 * - **Wasm component**: uses [WasmComponentBinaryProvider] to locate the core
 *   module at [moduleIndex] by its content offset/size.
 * - **Archive** (Unix `ar` / COFF): uses [ArchiveBinaryProvider] to find the
 *   member whose [PeArchiveMember.index] matches [moduleIndex].
 *
 * @return the extracted bytes, or `null` if extraction fails.
 */
fun extractNestedModuleBytes(parentData: ByteArray, moduleIndex: Int): ByteArray? {
    val buffer = parentData.toCommonByteBuffer()
    buffer.position(0)

    // Try as wasm component first.
    when (WasmBinaryProviderSelector.select(buffer)) {
        BinaryProviderType.WasmComponent -> {
            val provider = WasmComponentBinaryProvider(buffer)
            val module = provider.modules.getOrNull(moduleIndex) ?: return null
            return provider.submoduleBytes(module.contentOffset, module.contentSize)
        }
        else -> {}
    }

    // Try as archive.
    buffer.position(0)
    val nativeProvider = nativeOrGenericBinaryProvider(buffer)
    if (nativeProvider is ArchiveBinaryProvider) {
        val member = nativeProvider.members
            .filterNot { it.isBookkeeping }
            .find { it.index == moduleIndex }
            ?: return null
        return nativeProvider.memberBytes(member)?.toByteArray()
    }

    return null
}

/**
 * Holds the state for a single script tab: its file path and the latest
 * content read from the extension host.
 */
class ScriptTabState(
    val path: String,
    content: String = "",
) {
    var content by mutableStateOf(content)
}

/**
 * Holds the state for a diff view: the two binary payloads, their names, and the view the
 * diff opens on. For the size and functions diff the format (core Wasm, component, native) is sniffed
 * from the bytes by [BinaryDiffView].
 */
class DiffPayload(
    val leftData: ByteArray,
    val leftName: String,
    val rightData: ByteArray,
    val rightName: String,
    val mode: DiffViewMode = DiffViewMode.HEX,
)

/**
 * Extra tabs for formats that have a dedicated view rather than a table.
 *
 * [provider] is optional but worth passing: for a DEX it is a
 * [DexBinaryProvider] that has already parsed the file, so handing it over
 * avoids decoding the string table a second time. A .NET assembly gets its IL tab only from a
 * [PeBinaryProvider], or a [WasmBinaryProvider] holding a Blazor WebAssembly (Webcil) assembly. The DWARF tabs need it outright - they read
 * custom sections off an already-parsed wasm module and are skipped without one.
 */
fun computeExtraTabs(
    buffer: org.jetbrains.hexana.io.CommonByteBuffer,
    provider: BinaryProvider? = null,
): List<PanelTab> {
    // With a provider, its type decides, not the magic: a class file or DEX the user chose to
    // open as a generic binary must not get the bytecode tabs back. The magic stays the
    // signal only for callers that have no provider.
    if ((provider == null || provider is ClassFileBinaryProvider) && ClassFileBinaryProvider.isClassFile(buffer)) {
        val classFile = try {
            JavaClassFileParser.parse(buffer.duplicate().position(0))
        } catch (_: Exception) {
            null
        }
        return if (classFile != null) classFileExtraTabs(classFile) else emptyList()
    }
    if ((provider == null || provider is DexBinaryProvider) && DexBinaryProvider.isDexFile(buffer)) {
        val dex = (provider as? DexBinaryProvider)?.parsedDexFile
            ?: try {
                DexFileParser.parse(buffer.duplicate().position(0))
            } catch (_: Exception) {
                null
            }
        return if (dex != null) dexSmaliExtraTabs(dex, buffer) else emptyList()
    }
    // isManaged reads only the data directory; the metadata itself is decoded here, once, and
    // shared with the provider's table tabs.
    if (provider is PeBinaryProvider && provider.isManaged) {
        return provider.clrMetadata?.let { clrIlExtraTabs(it, provider.bytes, provider.portablePdb) }.orEmpty()
    }
    // A Blazor WebAssembly assembly: the IL view comes first, then whatever DWARF tabs the wrapper has (none so far).
    (provider as? WasmBinaryProvider)?.webcil?.let { assembly ->
        val il = assembly.clrMetadata?.let { clrIlExtraTabs(it, assembly.bytes, assembly.portablePdb) }.orEmpty()
        return il + dwarfExtraTabs(provider)
    }
    return dwarfExtraTabs(provider ?: return emptyList())
}

private const val MIN_PANEL_HEIGHT = 80.0
private const val DEFAULT_PANEL_HEIGHT = 250.0
private const val MIN_PANEL_WIDTH = 160.0
private const val DEFAULT_PANEL_WIDTH = 480.0

@Composable
fun BinaryEditorContent(
    fileName: String,
    /**
     * Path of the open file, or blank when it has none — a nested module
     * extracted from a parent, or a payload the host only pushed bytes for.
     * Script tabs surface it as `binary.path`.
     */
    filePath: String = "",
    parentFileName: String? = null,
    provider: BinaryProvider,
    extraTabs: List<PanelTab> = emptyList(),
    capabilities: WebUiCapabilities = WebUiCapabilities(),
    scriptTabs: List<ScriptTabState> = emptyList(),
    dialogPickedPath: String = "",
    dialogPickedContent: String = "",
    onDialogPickedPathConsumed: () -> Unit = {},
    onScriptTabConfirmed: (path: String, content: String) -> Unit = { _, _ -> },
    onScriptTabRemoved: (path: String) -> Unit = {},
    showSemanticHighlighting: Boolean = true,
    initialStructureRanges: List<StructureRange>? = null,
    fileTypeLabelOverride: String? = null,
    initialActiveTab: String = "Sections",
    onLegacyReparseRequested: ((ByteArray) -> Unit)? = null,
    workerWasmToolbarPresentation: WorkerWasmToolbarPresentation? = null,
    workerNativeImageToolbarPresentation: WorkerNativeImageToolbarPresentation? = null,
    workerSizeTooltip: List<Pair<String, String>>? = null,
    scriptExecution: ScriptExecution? = null,
    isDecompressed: Boolean = false,
    /**
     * Size on disk when the host loaded only the head of the file (it was larger than the host
     * can hold), else `null`. Such a view is read-only and says so above the hex view.
     */
    partialFileSize: Long? = null,
    /**
     * The whole file for the hex view, the data inspector and the status bar, when the host can
     * fetch bytes beyond [provider]'s head ([PagedHexBytes]); `null` shows the provider's bytes.
     */
    hexBytes: HexBytes? = null,
    /** The Blazor WebAssembly app [provider] belongs to, when the host read its directory. */
    blazorBundle: BlazorBundle? = null,
    /** The .NET AOT breakdown of [provider], when it is an AOT compiled `dotnet.native.wasm`. */
    monoAot: MonoAotReport? = null,
    /**
     * What the tabs cover while the host is still fetching the structures [provider] reads past
     * its head ([StructureBytesFetcher.coverageOverride]); `null` leaves it to the provider.
     */
    coverageOverride: ParseCoverage? = null,
    /**
     * Keys the state that outlives a rebuilt [provider] — the selected tab — when the caller
     * rebuilds it for the same file, as each [StructureBytesFetcher] round does. `null` keys it
     * on the provider.
     */
    tabStateKey: Any? = null,
    /** Searches the whole file on the host; used with a paged [hexBytes]. */
    onSearchFile: ((pattern: ByteArray, from: Long, reverse: Boolean) -> kotlin.js.Promise<Long>)? = null,
    /** Text of a key log the host just picked, or blank. */
    sslKeyLogContent: String = "",
    onSslKeyLogConsumed: () -> Unit = {},
    /**
     * Raw `features.json` pushed by the host (its ETag-validated cache, or the snapshot it
     * ships). Blank falls back to the snapshot committed in `plugins-shared`.
     */
    featureCatalogJson: String = "",
    /** Raw `.hexana/runtimes.json` pushed by the host; blank means nothing is declared. */
    runtimeTargetsJson: String = "",
    /**
     * Bumped by the host to open the target-runtimes dialog from outside the editor (the
     * `hexana.configureWasmRuntimes` command). A counter rather than a boolean so repeated
     * invocations reopen it without the caller having to reset a flag.
     */
    openRuntimeTargetsRequest: Int = 0,
    /** Raw `.hexana/file_associations.json` pushed by the host; blank means none. */
    fileAssociationsJson: String = "",
    /**
     * The key this file is stored under in [fileAssociationsJson], or blank when it cannot
     * carry a parser choice. Blank leaves the format badge a plain label.
     */
    fileAssociationKey: String = "",
    /**
     * Why the parser the associations name for this file is not fully in effect — it cannot
     * read the file, its provider script is missing or failed — or `null` when it is. The
     * caller built [provider], so it knows.
     */
    parserOverrideFailure: String? = null,
    /** The format badge's text instead of the detected format's, for a scripted provider in effect. */
    parserLabelOverride: String? = null,
    /** Providers the workspace's provider scripts define, offered in the parser menu. */
    scriptedProviders: List<ProviderRegistrationInfo> = emptyList(),
    /** Regions a scripted provider's `parse()` reported, tinted on top of the provider's own. */
    scriptStructureRanges: List<StructureRange> = emptyList(),
    /** Bumped by the host to open the file-associations dialog; see [openRuntimeTargetsRequest]. */
    openFileAssociationsRequest: Int = 0,
    /** Latest host request to select a table row; see [HexanaPanel]'s parameter of that name. */
    tableRowSelection: TableRowSelectionRequest? = null,
    /**
     * Whether [provider]'s registry table tabs are shown. `false` for a document served by the Hexana language
     * server: [provider] holds none of the file, the tabs come in [extraTabs], and the view is read-only.
     */
    includeProviderTabs: Boolean = true,
    /** Which path opened the file, shown in the toolbar; `null` shows no badge. */
    modeBadge: ToolbarModeBadge? = null,
    /** The "Editing disabled" tooltip instead of the computed one; `null` keeps the computed one. */
    editingDisabledNoticeOverride: String? = null,
    /** Called when the user selects another tab; [initialActiveTab] changes are not reported back. */
    onActiveTabChanged: ((String) -> Unit)? = null,
    /** The offset the hex view starts at, e.g. the place kept across a reopen. */
    initialHexTopOffset: Long = 0L,
    /** Called with the hex view's top offset whenever it changes. */
    onHexTopOffsetChange: ((Long) -> Unit)? = null,
    /** Called once, when the first hex row has its bytes (or at once for an empty file). */
    onFirstContentShown: (() -> Unit)? = null,
) {
    val selection = remember { HexSelectionState() }
    val buffer = remember(provider) { provider.bytes }

    val host = LocalHost.current

    // Parsed once per pushed payload rather than per composition: features.json is ~40 KB.
    val featureCatalog = remember(featureCatalogJson) {
        featureCatalogJson.takeIf { it.isNotBlank() }?.let(WasmFeatureCatalog::parse)
            ?: WasmFeatureCatalog.bundled
    }
    val runtimeTargets = remember(runtimeTargetsJson) {
        if (runtimeTargetsJson.isBlank()) RuntimeTargets.EMPTY else parseRuntimeTargets(runtimeTargetsJson)
    }
    // Only built where the host can persist the file; the browser webapp cannot, and the
    // proposals badges and the Compatibility tab then behave as they always have.
    val runtimeCompatibility = remember(featureCatalog, runtimeTargets, host.canEditRuntimeTargets) {
        if (host.canEditRuntimeTargets) WasmRuntimeCompatibility(featureCatalog, runtimeTargets) else null
    }
    var showRuntimeTargetsDialog by remember { mutableStateOf(false) }
    LaunchedEffect(openRuntimeTargetsRequest) {
        if (openRuntimeTargetsRequest > 0 && host.canEditRuntimeTargets) {
            showRuntimeTargetsDialog = true
        }
    }

    val fileAssociations = remember(fileAssociationsJson) { parseFileAssociations(fileAssociationsJson) }
    // The host owns the write and replies with `file-associations-loaded`; the caller then
    // rebuilds the provider with the new parser, so nothing changes here until the file has.
    // The schema lists the providers loaded now, so their ids complete in a hand-edit.
    val saveFileAssociations = { associations: FileAssociations ->
        host.saveFileAssociations(serializeFileAssociations(associations), serializeFileAssociationsSchema(scriptedProviders))
    }
    val parserChoice = if (host.canEditFileAssociations && fileAssociationKey.isNotBlank()) {
        ParserChoice(
            chosen = fileAssociations.parserFor(fileAssociationKey),
            failure = parserOverrideFailure,
            labelOverride = parserLabelOverride,
            scriptedProviders = scriptedProviders,
            onChoose = { parser -> saveFileAssociations(fileAssociations.with(fileAssociationKey, parser)) },
            onEdit = {
                host.openFileAssociationsFile(
                    serializeFileAssociations(fileAssociations),
                    serializeFileAssociationsSchema(scriptedProviders),
                )
            },
            onCreateScript = {
                host.createProviderScript(
                    providerScriptTemplate(PROVIDER_ID_PLACEHOLDER, PROVIDER_NAME_PLACEHOLDER),
                    ScriptApiReference.jsConfig(),
                )
            },
        )
    } else {
        null
    }
    var showFileAssociationsDialog by remember { mutableStateOf(false) }
    LaunchedEffect(openFileAssociationsRequest) {
        if (openFileAssociationsRequest > 0 && host.canEditFileAssociations) {
            showFileAssociationsDialog = true
        }
    }
    var panelHeight by remember { mutableStateOf(DEFAULT_PANEL_HEIGHT) }
    // Docked to the right of the hex view (VS Code's `hexana.tabsPanelPosition`); see TabsPanelDock.
    val dock = LocalTabsPanelDock.current
    val dockedRight = dock?.onRight == true
    var panelWidth by remember { mutableStateOf(DEFAULT_PANEL_WIDTH) }
    var panelExpanded by remember { mutableStateOf(false) }
    var activeTab by remember(tabStateKey ?: provider, initialActiveTab) { mutableStateOf(initialActiveTab) }
    if (onActiveTabChanged != null) {
        LaunchedEffect(activeTab) { if (activeTab != initialActiveTab) onActiveTabChanged(activeTab) }
    }
    var showDataInspector by remember { mutableStateOf(false) }

    val hasTopTab = remember(provider, extraTabs) {
        provider is WasmBinaryProvider || provider is WasmComponentBinaryProvider || extraTabs.any { it.label == "Top" }
    }

    // Edit state: tracks in-memory byte modifications. None for a partial view: overwriting the
    // file with its edited head would truncate it, and the state copies every loaded byte.
    // Without its own tabs the provider holds none of the file, so the view cannot edit it either.
    val isPartial = isPartialView(buffer.size, partialFileSize) || !includeProviderTabs
    // Whether the tabs miss anything past the loaded head; see ParseCoverage.
    val parseCoverage = remember(provider, partialFileSize, isPartial, coverageOverride) {
        partialFileSize?.takeIf { isPartial }?.let { size ->
            // A provider that knows it read only a prefix says best what it misses; one that
            // reads the whole file is only as complete as what has been fetched for it. A
            // provider whose tabs are not shown parsed nothing, and only the override counts.
            val own = provider.parseCoverage(size)
            if (own is ParseCoverage.Prefix && includeProviderTabs) own else coverageOverride ?: own
        }
    }
    val shownBytes: HexBytes = hexBytes ?: remember(buffer) { BufferHexBytes(buffer) }
    if (onFirstContentShown != null) {
        var firstContentReported by remember { mutableStateOf(false) }
        if (!firstContentReported && (shownBytes.size == 0L || shownBytes.byteOrNull(0) != null)) {
            SideEffect {
                firstContentReported = true
                onFirstContentShown()
            }
        }
    }
    val editState: HexEditState? = remember(provider, isPartial) {
        if (isPartial) null else HexEditState(buffer.toByteArray())
    }
    var overwriteShadow by remember { mutableStateOf<OverwriteShadow?>(null) }

    // PcapBinaryProvider.sslKeyLog is a plain `var`, invisible to Compose, so a
    // counter carries the change into the tab list's remember key. Installing
    // the key log here rather than in the toolbar matters: the toolbar gets
    // `provider` while HexanaPanel gets `liveProvider`, and the tab that has to
    // see the keys is the panel's.
    var sslKeyLogGeneration by remember(provider) { mutableStateOf(0) }
    var sslKeyLogSessionCount by remember(provider) { mutableStateOf(0) }
    LaunchedEffect(provider, sslKeyLogContent) {
        if (sslKeyLogContent.isBlank()) return@LaunchedEffect
        val pcap = provider as? PcapBinaryProvider
        if (pcap != null) {
            val keyLog = SslKeyLog.parse(sslKeyLogContent)
            if (keyLog.isNotEmpty) {
                pcap.sslKeyLog = keyLog
                sslKeyLogSessionCount = keyLog.sessionCount
                sslKeyLogGeneration++
            }
        }
        onSslKeyLogConsumed()
    }

    // Reparse counter: incremented after overwrite/discard to rebuild the provider.
    // Keyed on the provider: the host can hand this composable a different one for the same
    // file (a parser chosen for it), and a counter left over from the old one would keep
    // `liveProvider` — and with it the tabs and the problems — on the provider before.
    var reparseCounter by remember(provider) { mutableStateOf(0) }

    // Live provider rebuilt from edited bytes when reparseCounter changes.
    val liveProvider = remember(provider, reparseCounter) {
        if (reparseCounter == 0) provider
        else {
            val liveBuffer = editState?.toBuffer() ?: return@remember provider
            try {
                when (provider) {
                    is WasmBinaryProvider -> WasmBinaryProvider(liveBuffer)
                    is WasmComponentBinaryProvider -> WasmComponentBinaryProvider(liveBuffer)
                    else -> GenericBinaryProvider(liveBuffer)
                }
            } catch (_: Throwable) {
                GenericBinaryProvider(liveBuffer)
            }
        }
    }

    // `selection` is deliberately unkeyed - the cursor survives a reparse - but
    // detail bytes belong to the provider they were dissected from, and this one
    // app instance is reused for whatever the host opens next: a nested module,
    // or the same file reparsed after an edit. Neither must leave the panel
    // showing plaintext from a binary that is no longer on screen.
    LaunchedEffect(liveProvider) {
        selection.rowDetail = null
        selection.showRowDetail = false
    }

    // A worker presentation means the binary was parsed off the UI thread; counting
    // problems here would parse it again on this one.
    val countsProblems = workerWasmToolbarPresentation == null && workerNativeImageToolbarPresentation == null
    // The toolbar's problems badge. Counted from `liveProvider` - the provider the Problems
    // tab is built from, so a reparse after an edit updates both - and in an effect, because
    // inspecting is a whole-file parse that must not hold up the frame that shows the file.
    var problems by remember(liveProvider, runtimeCompatibility) { mutableStateOf<List<BinaryProblem>>(emptyList()) }
    LaunchedEffect(liveProvider, runtimeCompatibility, countsProblems) {
        if (!countsProblems) return@LaunchedEffect
        problems = runCatching { inspectBinary(liveProvider, InspectionContext(runtimeCompatibility)) }
            .getOrDefault(emptyList())
    }

    Div({
        classes("hexana-editor")
        style {
            display(DisplayStyle.Flex)
            property("flex-direction", "column")
            width(100.percent)
            height(100.percent)
            property("overflow", "hidden")
        }
    }) {
        EditorToolbar(
            fileName = fileName,
            parentFileName = parentFileName,
            size = buffer.size,
            fileSize = partialFileSize?.takeIf { isPartial },
            provider = provider,
            onSizeClick = if (hasTopTab) {{ activeTab = "Top" }} else null,
            editState = editState,
            overwriteShadow = overwriteShadow,
            onOverwriteShadowChanged = { overwriteShadow = it },
            onReparseAfterOverwrite = {
                val edited = editState?.getEditedBytes()
                if (edited != null && onLegacyReparseRequested != null) onLegacyReparseRequested(edited) else reparseCounter++
            },
            onOpenSbomTab = { activeTab = "SBOM" },
            runtimeCompatibility = runtimeCompatibility,
            onOpenCompatibilityTab = if (runtimeCompatibility != null) {
                { activeTab = "Compatibility" }
            } else {
                null
            },
            problems = problems,
            onOpenProblemsTab = if (countsProblems) {
                { activeTab = PROBLEMS_TAB_NAME }
            } else {
                null
            },
            fileTypeLabelOverride = fileTypeLabelOverride,
            workerWasmToolbarPresentation = workerWasmToolbarPresentation,
            workerNativeImageToolbarPresentation = workerNativeImageToolbarPresentation,
            workerSizeTooltip = workerSizeTooltip,
            isDecompressed = isDecompressed,
            sslKeyLogSessionCount = sslKeyLogSessionCount,
            parserChoice = parserChoice,
            modeBadge = modeBadge,
            editingDisabledNotice = if (editingDisabledNoticeOverride != null) {
                editingDisabledNoticeOverride
            } else if (isPartial && partialFileSize != null && parseCoverage != null) {
                // A paged hex view shows the whole file; otherwise it shows the loaded head too.
                if (hexBytes != null) {
                    largeFileNotice(partialFileSize, parseCoverage)
                } else {
                    partialViewNotice(buffer.size, partialFileSize, parseCoverage)
                }
            } else {
                null
            },
            parseCoverage = parseCoverage,
        )
        // One element tree for both docks, switched by `flex-direction` alone: moving the hex view
        // or the panel to another parent would recreate them or, moved as nodes, reset the scroll
        // position of every scrolled element inside (the browser does that to a moved element),
        // leaving virtualized tables rendering rows for an offset they are no longer at.
        Div({
            classes("hexana-editor-split")
            style {
                display(DisplayStyle.Flex)
                property("flex-direction", if (dockedRight) "row" else "column")
                property("flex", "1 1 0")
                property("min-height", "0")
                property("overflow", "hidden")
            }
        }) {
            Div({
                classes("hexana-hex-area")
                style {
                    display(DisplayStyle.Flex)
                    property("flex-direction", "column")
                    property("flex", "1 1 0")
                    property("min-height", "0")
                    // Lets an expanded right-docked panel squeeze the hex view down to a thin strip.
                    property("min-width", "0")
                    property("overflow", "hidden")
                }
            }) {
                Div({
                    style {
                        display(DisplayStyle.Flex)
                        property("flex", "1 1 0")
                        property("overflow", "hidden")
                        property("min-height", "0")
                    }
                }) {
                    HexViewerPanel(
                        bytes = shownBytes,
                        onSearchFile = onSearchFile,
                        selection = selection,
                        editState = editState,
                        structureRanges = remember(provider, initialStructureRanges, showSemanticHighlighting, scriptStructureRanges) {
                            if (showSemanticHighlighting) {
                                ((initialStructureRanges ?: provider.structureRanges) + scriptStructureRanges).sortedBy { it.offset }
                            } else {
                                emptyList()
                            }
                        },
                        onTabChangeRequest = { tabName -> activeTab = tabName },
                        initialTopOffset = initialHexTopOffset,
                        onTopOffsetChange = onHexTopOffsetChange,
                    )
                    if (showDataInspector) {
                        DataInspectorPanel(bytes = shownBytes, selection = selection)
                    }
                    // A second, independent column: the row detail panel shows bytes
                    // that are not in the file, so it has nothing to do with the
                    // inspector's view of the cursor and neither one closes the other.
                    if (selection.showRowDetail) {
                        RowDetailPanel(selection = selection)
                    }
                }
                SelectionStatusBar(
                    selection = selection,
                    totalBytes = shownBytes.size,
                    showDataInspector = showDataInspector,
                    onToggleDataInspector = { showDataInspector = !showDataInspector },
                )
            }
            HexanaPanel(
                provider = liveProvider,
                selection = selection,
                fileName = fileName,
                filePath = filePath,
                heightPx = panelHeight,
                activeTab = activeTab,
                onActiveTabChange = { activeTab = it },
                extraTabs = extraTabs,
                capabilities = capabilities,
                scriptTabs = scriptTabs,
                dialogPickedPath = dialogPickedPath,
                dialogPickedContent = dialogPickedContent,
                onDialogPickedPathConsumed = onDialogPickedPathConsumed,
                onScriptTabConfirmed = onScriptTabConfirmed,
                onScriptTabRemoved = onScriptTabRemoved,
                scriptExecution = scriptExecution,
                sslKeyLogGeneration = sslKeyLogGeneration,
                runtimeCompatibility = runtimeCompatibility,
                // Both describe the module as the host read it from disk: its integrity against the
                // manifest, its functions' offsets and the symbol-map names attached to [provider]. A
                // provider rebuilt from edited bytes has none of that, so its tabs go without them.
                blazorBundle = blazorBundle.takeIf { liveProvider === provider },
                monoAot = monoAot.takeIf { liveProvider === provider },
                onConfigureRuntimes = if (host.canEditRuntimeTargets) {
                    { showRuntimeTargetsDialog = true }
                } else {
                    null
                },
                tableRowSelection = tableRowSelection,
                // Dragging down shrinks the panel, which sits below the divider.
                onResize = { deltaY -> panelHeight = (panelHeight - deltaY).coerceAtLeast(MIN_PANEL_HEIGHT) },
                dockedRight = dockedRight,
                widthPx = panelWidth,
                expanded = panelExpanded,
                onToggleExpanded = { panelExpanded = !panelExpanded },
                onToggleDock = dock?.let { d -> { d.setOnRight(!d.onRight) } },
                // A drag from the expanded state starts at the panel's real width (HexanaPanel measures
                // it at mouse-down), so the divider follows the pointer.
                onResizeWidth = { newWidth ->
                    panelExpanded = false
                    panelWidth = newWidth.coerceAtLeast(MIN_PANEL_WIDTH)
                },
                includeProviderTabs = includeProviderTabs,
            )
        }
    }

    if (showRuntimeTargetsDialog) {
        RuntimeTargetsDialog(
            catalog = featureCatalog,
            current = runtimeTargets,
            onConfirm = { targets ->
                // The host owns the write and replies with `runtime-targets-loaded`, which is
                // also how an edit made outside the editor reaches this state.
                // The schema is generated from the same catalog the dialog offered, so the
                // names it completes on a later hand-edit match what was picked here.
                host.saveRuntimeTargets(
                    serializeRuntimeTargets(targets),
                    serializeRuntimeTargetsSchema(featureCatalog),
                )
                showRuntimeTargetsDialog = false
            },
            onCancel = { showRuntimeTargetsDialog = false },
        )
    }

    if (showFileAssociationsDialog) {
        FileAssociationsDialog(
            current = fileAssociations,
            scriptedProviders = scriptedProviders,
            onConfirm = { associations ->
                saveFileAssociations(associations)
                showFileAssociationsDialog = false
            },
            onCancel = { showFileAssociationsDialog = false },
        )
    }
}
