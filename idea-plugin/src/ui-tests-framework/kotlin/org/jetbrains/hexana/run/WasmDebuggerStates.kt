package org.jetbrains.hexana.run

/**
 * State-only view of the "Wasm" debugger tab, shared by every debug process that
 * shows it (CDP, wasmtime, WAMR). Exposes no controls: it reports what the tab
 * currently presents so the UI-driver tests can assert on it.
 *
 * [selectedOffset] is `-1` and [selectedInstruction] empty when no row is
 * highlighted (no pause yet, resumed session, or a non-wasm frame).
 */
internal data class WasmDebuggerTabState(
    /** False when the project has no live debug session (none started, or already stopped). */
    val sessionActive: Boolean,
    val sessionSuspended: Boolean,
    /** True once the tab has been added to the debugger layout. */
    val tabRegistered: Boolean,
    /** True while the tab is the selected content; switches stepping to instruction granularity. */
    val tabSelected: Boolean,
    val disassemblyRowCount: Int,
    val selectedRow: Int,
    val selectedOffset: Int,
    val selectedInstruction: String,
    val operandStackRowCount: Int,
    val selectedModuleId: Int?,
) {
    companion object {
        /** State for a project without a live debug session. */
        val NO_SESSION = WasmDebuggerTabState(
            sessionActive = false,
            sessionSuspended = false,
            tabRegistered = false,
            tabSelected = false,
            disassemblyRowCount = 0,
            selectedRow = -1,
            selectedOffset = -1,
            selectedInstruction = "",
            operandStackRowCount = 0,
            selectedModuleId = null,
        )
    }
}

/**
 * Reads the current [WasmDebuggerTabState] off the tab's models. Must be called
 * on the EDT: [WasmDisassemblyPanel.table] selection is Swing state.
 */
internal fun wasmDebuggerTabStateOf(
    sessionSuspended: Boolean,
    tabRegistered: Boolean,
    tabSelected: Boolean,
    disassemblyPanel: WasmDisassemblyPanel,
    stackModel: WasmStackTableModel,
    selectedModuleId: Int? = null,
): WasmDebuggerTabState {
    val rowCount = disassemblyPanel.model.rowCount()
    val selectedRow = disassemblyPanel.table.selectedRow
    val highlighted = selectedRow in 0 until rowCount
    return WasmDebuggerTabState(
        sessionActive = true,
        sessionSuspended = sessionSuspended,
        tabRegistered = tabRegistered,
        tabSelected = tabSelected,
        disassemblyRowCount = rowCount,
        selectedRow = selectedRow,
        selectedOffset = if (highlighted) disassemblyPanel.model.offsetAt(selectedRow) else -1,
        selectedInstruction = if (highlighted) disassemblyPanel.model.instructionAt(selectedRow) else "",
        operandStackRowCount = stackModel.rowCount,
        selectedModuleId = if (highlighted) selectedModuleId else null,
    )
}

/** What the "Wasm" tab of this session currently presents. Must be called on the EDT. */
internal fun CdpDebugProcess.wasmTabState(): WasmDebuggerTabState = wasmDebuggerTabStateOf(
    sessionSuspended = session.isSuspended,
    tabRegistered = wasmTabRegistered,
    tabSelected = disassemblyTabSelected,
    disassemblyPanel = wasmDisassemblyPanel,
    stackModel = wasmStackModel,
)

/** What the "Wasm" tab of this session currently presents. Must be called on the EDT. */
internal fun WasmDebugProcess.wasmTabState(): WasmDebuggerTabState = wasmDebuggerTabStateOf(
    sessionSuspended = session.isSuspended,
    tabRegistered = wasmTabRegistered,
    tabSelected = disassemblyTabSelected,
    disassemblyPanel = wasmDisassemblyPanel,
    stackModel = wasmStackModel,
    selectedModuleId = selectedWasmModuleId,
)

/** What a CDP session shows, for the What's New captures. */
internal data class CdpDebuggerCaptureState(
    val sessionSuspended: Boolean,
    val wasmFrame: Boolean,
    val wasmTabRegistered: Boolean,
    val disassemblyRowCount: Int,
    val selectedDisassemblyRow: Int,
    val operandStackRowCount: Int,
)

/** Reads the [CdpDebuggerCaptureState] of this session. Must be called on the EDT. */
internal fun CdpDebugProcess.whatsNewCaptureState(): CdpDebuggerCaptureState {
    val frame = session.currentStackFrame
    return CdpDebuggerCaptureState(
        sessionSuspended = session.isSuspended,
        wasmFrame = frame is CdpStackFrame || frame is CdpInlinedStackFrame,
        wasmTabRegistered = wasmTabRegistered,
        disassemblyRowCount = wasmDisassemblyModel.rowCount(),
        selectedDisassemblyRow = wasmDisassemblyPanel.table.selectedRow,
        operandStackRowCount = wasmStackModel.rowCount,
    )
}

/** What a Wasmtime or WAMR session shows, for the What's New captures. */
internal data class WasmDebuggerCaptureState(
    val sessionSuspended: Boolean,
    val engine: String,
    val wasmTabAvailable: Boolean,
    val wasmTabSelected: Boolean,
    val disassemblyRowCount: Int,
    val selectedDisassemblyRow: Int,
    val selectedOffset: Int?,
    val selectedInstruction: String?,
    val operandRows: List<OperandRow>,
) {
    data class OperandRow(val index: Int, val type: String, val value: String)
}

/** Reads the [WasmDebuggerCaptureState] of this session. Must be called on the EDT. */
internal fun WasmDebugProcess.whatsNewCaptureState(): WasmDebuggerCaptureState {
    val selectedRow = wasmDisassemblyPanel.table.selectedRow
    val selectedOffset = selectedRow.takeIf { it >= 0 }?.let(wasmDisassemblyModel::offsetAt)
    val selectedInstruction = selectedRow.takeIf { it >= 0 }
        ?.let { wasmDisassemblyModel.getValueAt(it, 1).toString() }
    val operandRows = (0 until wasmStackModel.rowCount).map { row ->
        WasmDebuggerCaptureState.OperandRow(
            index = wasmStackModel.getValueAt(row, 0).toString().toInt(),
            type = wasmStackModel.getValueAt(row, 1).toString(),
            value = wasmStackModel.getValueAt(row, 2).toString(),
        )
    }
    return WasmDebuggerCaptureState(
        sessionSuspended = session.isSuspended,
        engine = engine.name,
        wasmTabAvailable = wasmTabAvailable,
        wasmTabSelected = disassemblyTabSelected,
        disassemblyRowCount = wasmDisassemblyModel.rowCount(),
        selectedDisassemblyRow = selectedRow,
        selectedOffset = selectedOffset,
        selectedInstruction = selectedInstruction,
        operandRows = operandRows,
    )
}
