package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.intellij.icons.AllIcons
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.breakpoints.BreakpointMenuHandler
import org.jetbrains.hexana.breakpoints.BreakpointMenuTarget
import org.jetbrains.hexana.breakpoints.FieldLeaveGuard
import org.jetbrains.hexana.breakpoints.LocalBreakpointMenu
import org.jetbrains.hexana.breakpoints.SessionBreakpointState
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.MaterializationState
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/** Width reserved for the breakpoint gutter column. */
val GUTTER_WIDTH = 16.dp

/**
 * Per-row gutter mark derived from [BinaryBreakpoint] + [SessionBreakpointState].
 *
 * [state] is null when no debug session is active (breakpoint is not yet materialized).
 */
data class GutterMark(
    val breakpointId: String,
    val enabled: Boolean,
    val rehomed: Boolean,
    val stale: Boolean,
    val state: MaterializationState?,
    val detail: String?,
)

/**
 * Combines the persistent breakpoint registry and the per-session materialization states
 * into a [marks] flow keyed by byte offset (WASM) or virtual address as Long (native).
 *
 * The combine runs on the [scope]'s dispatcher; callers collect [marks] in a Composable
 * via [kotlinx.coroutines.flow.StateFlow.collectAsState].
 *
 * Only breakpoints whose [BinaryBreakpoint.identity] matches [identity] appear in the map.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GutterMarksModel(
    breakpointsFlow: StateFlow<List<BinaryBreakpoint>>,
    sessionStatesFlow: StateFlow<Map<String, SessionBreakpointState>>,
    private val identity: BinaryIdentity,
    scope: CoroutineScope,
) {
    val marks: StateFlow<Map<Long, GutterMark>> = combine(
        breakpointsFlow,
        sessionStatesFlow,
    ) { breakpoints, sessionStates ->
        val result = mutableMapOf<Long, GutterMark>()
        for (bp in breakpoints) {
            if (!identity.matches(bp.identity)) continue
            val sessionState = sessionStates[bp.id]
            val mark = GutterMark(
                breakpointId = bp.id,
                enabled = bp.enabled,
                rehomed = bp.rehomed,
                stale = bp.stale,
                state = sessionState?.state,
                detail = sessionState?.detail,
            )
            val key: Long = when (val anchor = bp.anchor) {
                is BinaryAnchor.Wasm -> anchor.byteOffset
                is BinaryAnchor.Native -> anchor.virtualAddress.toLong()
            }
            // First breakpoint at each offset wins (multiple breakpoints at the same
            // position are not expected but are not forbidden by the registry).
            result.putIfAbsent(key, mark)
        }
        result
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = emptyMap(),
    )
}

/** How a [GutterMark] looks, and what a screen reader says for it. */
data class GutterIcon(val key: IconKey, val text: String)

/** The icon for [mark]: the one that the IDE's own gutter uses for a breakpoint in this state. */
fun gutterIcon(mark: GutterMark): GutterIcon {
    val (key, textKey) = when {
        mark.stale -> AllIconsKeys.Debugger.Db_obsolete to "hexana.breakpoint.mark.stale"
        !mark.enabled -> AllIconsKeys.Debugger.Db_disabled_breakpoint to "hexana.breakpoint.mark.disabled"
        else -> when (mark.state) {
            MaterializationState.VERIFIED -> AllIconsKeys.Debugger.Db_verified_breakpoint to "hexana.breakpoint.mark.verified"
            MaterializationState.FAILED -> AllIconsKeys.Debugger.Db_invalid_breakpoint to "hexana.breakpoint.mark.failed"
            // The IDE has no icon for "not confirmed".
            MaterializationState.PENDING, MaterializationState.DEGRADED ->
                AllIconsKeys.Debugger.Db_set_breakpoint to "hexana.breakpoint.mark.unconfirmed"
            null -> AllIconsKeys.Debugger.Db_set_breakpoint to "hexana.breakpoint.mark.enabled"
        }
    }
    return GutterIcon(key, HexanaBundle.message(textKey))
}

/**
 * Single gutter cell composable for one instruction row.
 *
 * - [mark] null: no breakpoint at this row, an empty click target.
 * - [mark] non-null: [icon] shows the state of the breakpoint.
 * - [onToggle] called on left-click; adds or removes a breakpoint at this row.
 * - [onDelete] called with the breakpoint ID on a long press; removes the breakpoint.
 *   Null when no breakpoint is present or when deletion is not supported.
 *
 * A right-click on a mark opens the menu of [LocalBreakpointMenu]. Without that menu it does nothing.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BreakpointGutterCell(
    mark: GutterMark?,
    onToggle: () -> Unit,
    onDelete: ((String) -> Unit)? = null,
    icon: @Composable (GutterMark) -> Unit = {
        val look = gutterIcon(it)
        Icon(look.key, contentDescription = look.text, iconClass = AllIcons::class.java)
    },
) {
    val menu = LocalBreakpointMenu.current
    val focus = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(GUTTER_WIDTH, GUTTER_WIDTH)
            .drawWithContent {
                drawContent()
                if (isFocused) drawFocusOutline()
            }
            .focusRequester(focus)
            .onFocusChanged { isFocused = it.isFocused }
            .then(if (menu != null) Modifier.menuTarget(menu, mark, focus, isCell = true).opensMenu(menu, mark, focus) else Modifier)
            .combinedClickable(
                onClick = {
                    onToggle()
                    if (menu != null) focus.requestFocus()
                },
                onLongClick = if (mark != null && onDelete != null) {
                    { onDelete(mark.breakpointId) }
                } else null,
            ),
    ) {
        if (mark != null) icon(mark)
    }
}

private fun DrawScope.drawFocusOutline() {
    val width = 1.dp.toPx()
    drawRect(
        color = Color(JBUI.CurrentTheme.Focus.focusColor().rgb),
        topLeft = Offset(width / 2, width / 2),
        size = Size(size.width - width, size.height - width),
        style = Stroke(width),
    )
}

/**
 * For the row that holds a [BreakpointGutterCell] with [mark] and its instruction: while the focus is in the row, the menu
 * can be opened from the keyboard. [instruction] gets the focus back after the menu.
 */
@Composable
internal fun Modifier.breakpointMenuRow(mark: GutterMark?, instruction: FocusRequester? = null): Modifier {
    val menu = LocalBreakpointMenu.current ?: return this
    return menuTarget(menu, mark, instruction, isCell = false)
}

/** Reports a row, or its gutter cell, to [menu] while it has the focus. */
@Composable
private fun Modifier.menuTarget(menu: BreakpointMenuHandler, mark: GutterMark?, focus: FocusRequester?, isCell: Boolean): Modifier {
    val currentMark by rememberUpdatedState(mark)
    val density = LocalDensity.current
    val coordinates = remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
    val target = remember(menu, density, focus) {
        BreakpointMenuTarget(
            mark = { currentMark },
            // The lower left corner of the cell, which is centred vertically at the start of the row.
            position = {
                coordinates.value?.takeIf { it.isAttached }?.let {
                    it.localToRoot(Offset(0f, (it.size.height + with(density) { GUTTER_WIDTH.toPx() }) / 2))
                } ?: Offset.Zero
            },
            density = density,
            cellFocused = isCell,
            focus = focus,
        )
    }
    DisposableEffect(target, mark) {
        menu.markChanged(target)
        onDispose { }
    }
    DisposableEffect(target) {
        onDispose { menu.focusChanged(target, false) }
    }
    return this
        .onGloballyPositioned { coordinates.value = it }
        .onFocusChanged { menu.focusChanged(target, it.hasFocus) }
}

/** Opens [menu] on a secondary press, before the click handlers of the cell see the press. Without a [mark] nothing opens. */
@Composable
private fun Modifier.opensMenu(menu: BreakpointMenuHandler, mark: GutterMark?, focus: FocusRequester): Modifier {
    val currentMark by rememberUpdatedState(mark)
    val coordinates = remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
    return this
        .onGloballyPositioned { coordinates.value = it }
        .pointerInput(menu, focus) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Press) continue
                    // The secondary click of a Mac. The click handlers would take it for a left click.
                    val isMacCtrlClick = SystemInfo.isMac && event.buttons.isPrimaryPressed && event.keyboardModifiers.isCtrlPressed
                    if (!event.buttons.isSecondaryPressed && !isMacCtrlClick) continue
                    // Also without a mark: the text selection around the rows would open its own "Copy" menu.
                    event.changes.forEach { it.consume() }
                    val pressed = currentMark ?: continue
                    // An open text field keeps the focus, because its edit is not finished.
                    if (!menu.isFieldFocused) focus.requestFocus()
                    val position = coordinates.value?.localToRoot(event.changes.first().position) ?: continue
                    menu.show(pressed, position, this@pointerInput)
                }
            }
        }
}

/**
 * For a text field of a WAT row: [onLeave] runs when the field loses the focus for good, and not when the breakpoint menu
 * takes it for a moment. [focus] belongs to the field. Other [keys] mean another row.
 */
@Composable
internal fun Modifier.onFieldLeft(focus: FocusRequester?, vararg keys: Any?, onLeave: () -> Unit): Modifier {
    val menu = LocalBreakpointMenu.current
    val currentOnLeave by rememberUpdatedState(onLeave)
    val guard = remember(menu, *keys) {
        FieldLeaveGuard(isMenuShowing = { menu?.isShowing == true }, onLeave = { currentOnLeave() })
    }
    DisposableEffect(menu, guard) {
        onDispose { menu?.fieldClosed(guard) }
    }
    return onFocusChanged {
        if (menu != null && focus != null) menu.fieldFocusChanged(guard, focus, it.isFocused) else guard.focusChanged(it.isFocused)
    }
}
