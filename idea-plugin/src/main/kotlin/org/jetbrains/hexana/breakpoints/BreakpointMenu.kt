package org.jetbrains.hexana.breakpoints

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Density
import com.intellij.ide.ui.UISettingsUtils
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.PopupMenuListenerAdapter
import com.intellij.xdebugger.XDebuggerBundle
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.ui.panel.GutterMark
import java.awt.Component
import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPopupMenu
import javax.swing.JRootPane
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent

private val MENU_PLACE = ActionPlaces.getPopupPlace("HexanaBreakpointGutter")
private const val VIEW_BREAKPOINTS = "ViewBreakpoints"
private const val EDIT_BREAKPOINT = "EditBreakpoint"
private const val SHOW_POPUP_MENU = "ShowPopupMenu"

/** The menu of the breakpoint marks below. Null where the marks have no menu, as in tests. */
val LocalBreakpointMenu = staticCompositionLocalOf<BreakpointMenuHandler?> { null }

/** Gives the breakpoint marks in [content] the menu of [menu]. */
@Composable
internal fun ProvideBreakpointMenu(menu: BreakpointMenuHandler, content: @Composable () -> Unit) {
    val focusManager = LocalFocusManager.current
    SideEffect { menu.clearComposeFocus = { focusManager.clearFocus() } }
    CompositionLocalProvider(LocalBreakpointMenu provides menu, content = content)
}

/**
 * The context menu of [mark]. The first item sets the state that it names, whatever the state is by then. [host] is the
 * component that the menu belongs to. [onOpenDialog] runs before the Breakpoints dialog opens.
 */
fun breakpointMenuGroup(project: Project, mark: GutterMark, host: JComponent, onOpenDialog: () -> Unit = {}): ActionGroup =
    DefaultActionGroup().apply {
        add(SetEnabledAction(project, mark))
        add(RemoveAction(project, mark))
        addSeparator()
        add(OpenDialogAction(host, onOpenDialog))
    }

private class SetEnabledAction(private val project: Project, private val mark: GutterMark) : DumbAwareAction(
    XDebuggerBundle.message(
        if (mark.enabled) "xdebugger.disable.breakpoint.action.text" else "xdebugger.enable.breakpoint.action.text",
    ),
) {
    /** A stale breakpoint never reaches a debugger. */
    private val isPossible = mark.enabled || !mark.stale

    init {
        if (!isPossible) templatePresentation.description = HexanaBundle.message("hexana.breakpoint.menu.enable.stale.description")
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isPossible
    }

    override fun actionPerformed(e: AnActionEvent) =
        XBreakpointMirror.getInstance(project).setEnabled(mark.breakpointId, !mark.enabled)
}

private class RemoveAction(private val project: Project, private val mark: GutterMark) :
    DumbAwareAction(XDebuggerBundle.message("xdebugger.remove.line.breakpoint.action.text")) {

    override fun actionPerformed(e: AnActionEvent) = XBreakpointMirror.getInstance(project).remove(mark.breakpointId)
}

/** Runs the platform action that opens the Breakpoints dialog. There is no supported call to select a breakpoint in it. */
private class OpenDialogAction(private val host: JComponent, private val onOpenDialog: () -> Unit) :
    DumbAwareAction(HexanaBundle.message("hexana.breakpoint.menu.edit")) {
    private val platformAction = ActionManager.getInstance().getAction(VIEW_BREAKPOINTS)

    override fun getActionUpdateThread() = platformAction?.actionUpdateThread ?: ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = platformAction != null && run {
            val presentation = platformAction.templatePresentation.clone()
            val event = AnActionEvent.createEvent(e.dataContext, presentation, e.place, ActionUiKind.POPUP, null)
            // The older one of two equal calls, because Hexana also runs in 2025.2.
            @Suppress("DEPRECATION")
            ActionUtil.performDumbAwareUpdate(platformAction, event, false)
            presentation.isEnabled
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (platformAction == null) return
        onOpenDialog()
        ActionManager.getInstance().tryToExecute(platformAction, null, host, MENU_PLACE, true)
    }
}

/**
 * A row, or its gutter cell, that has the keyboard focus. [position] is the lower left corner of the cell in Compose pixels
 * of the host. [cellFocused] tells the cell from the rest of the row. [focus] gets the focus back after the menu.
 */
class BreakpointMenuTarget(
    val mark: () -> GutterMark?,
    val position: () -> Offset,
    val density: Density,
    val cellFocused: Boolean,
    internal val focus: FocusRequester? = null,
)

/**
 * Opens the menu of the breakpoint marks in one editor, from the mouse and from the keyboard, and takes care of the focus:
 * it goes back to where it was, and a text field that is being edited does not count as left because of the menu.
 *
 * All calls are on the EDT. [host] is the Swing component that shows the marks. It is asked for late, because the marks are
 * created before it.
 */
open class BreakpointMenuHandler(private val project: Project, private val host: () -> JComponent?) {

    /** One opened menu, until the focus has settled after it. */
    private class Showing(val swingFocus: Component?, val composeFocus: FocusRequester?) {
        var returnsFocus = true
    }

    private class Field(val guard: FieldLeaveGuard, val focus: FocusRequester)

    private var showing: Showing? = null

    /** The text field that has the focus, or that lost it to the menu. */
    private var openField: Field? = null
    private val heldBackFields = mutableSetOf<FieldLeaveGuard>()
    private val focusedParts = mutableListOf<BreakpointMenuTarget>()
    private val keyboardAction by lazy { ShowBreakpointMenuAction(this) }

    internal var clearComposeFocus: () -> Unit = {}

    /** From just before the menu opens until the focus has settled after it. */
    internal val isShowing: Boolean get() = showing != null

    /** A text field of a row has the focus. */
    internal val isFieldFocused: Boolean get() = openField != null

    /** The row that has the keyboard focus. Setting it updates the keys that open the menu. */
    var target: BreakpointMenuTarget? = null
        set(value) {
            field = value
            updateShortcuts()
        }

    // ---- Keyboard ----

    internal fun focusChanged(part: BreakpointMenuTarget, hasFocus: Boolean) {
        if (part in focusedParts == hasFocus) return
        if (hasFocus) focusedParts += part else focusedParts -= part
        target = focusedParts.lastOrNull { it.cellFocused } ?: focusedParts.lastOrNull()
    }

    internal fun markChanged(part: BreakpointMenuTarget) {
        if (part === target) updateShortcuts()
    }

    /**
     * The keys are registered only while they apply, so that the IDE's own actions run everywhere else. They are read from
     * the active keymap each time.
     */
    private fun updateShortcuts() {
        val host = host() ?: return
        keyboardAction.unregisterCustomShortcutSet(host)
        val target = target?.takeIf { it.mark() != null } ?: return
        val actions = if (target.cellFocused) listOf(EDIT_BREAKPOINT, SHOW_POPUP_MENU) else listOf(EDIT_BREAKPOINT)
        val shortcuts = ShortcutSet { actions.flatMap { KeymapUtil.getActiveKeymapShortcuts(it).shortcuts.toList() }.toTypedArray() }
        keyboardAction.registerCustomShortcutSet(shortcuts, host)
    }

    // ---- Text fields ----

    /** Every text field of a row reports its focus here, with the [focus] requester that brings it back. */
    fun fieldFocusChanged(guard: FieldLeaveGuard, focus: FocusRequester, focused: Boolean) {
        if (focused) {
            openField = Field(guard, focus)
        } else if (openField?.guard === guard) {
            if (isShowing) heldBackFields += guard else openField = null
        }
        guard.focusChanged(focused)
    }

    internal fun fieldClosed(guard: FieldLeaveGuard) {
        if (openField?.guard === guard) openField = null
        heldBackFields -= guard
    }

    // ---- Menu ----

    /** Opens the menu of [mark] at [position], which is in Compose pixels of the host. */
    open fun show(mark: GutterMark, position: Offset, density: Density) {
        val host = host() ?: return
        val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val current = Showing(
            // Another component can still be the owner if the click that opens the menu has just asked for the focus.
            swingFocus = focusOwner?.takeIf { SwingUtilities.isDescendingFrom(it, host) }
                ?: IdeFocusManager.getInstance(project).getFocusTargetFor(host),
            composeFocus = openField?.focus ?: target?.focus,
        )
        showing = current
        var isVisible = false
        try {
            val menu = ActionManager.getInstance().createActionPopupMenu(
                MENU_PLACE,
                breakpointMenuGroup(project, mark, host, onOpenDialog = { leaveForDialog(current) }),
            )
            menu.setTargetComponent(host)
            val popup = menu.component
            popup.addPopupMenuListener(object : PopupMenuListenerAdapter() {
                override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                    if (isClickOutside(popup)) current.returnsFocus = false
                    settleLater(current)
                }
            })
            // Jewel multiplies the density of Compose by the zoom of the IDE. Swing coordinates do not have that factor.
            val scale = density.density / (UISettingsUtils.getInstance().currentIdeScale.takeIf { it > 0f } ?: 1f)
            popup.show(host, (position.x / scale).toInt(), (position.y / scale).toInt())
            isVisible = popup.isVisible
        } finally {
            if (!isVisible) settled(current)
        }
    }

    private fun isClickOutside(popup: JPopupMenu): Boolean {
        val click = EventQueue.getCurrentEvent() as? MouseEvent ?: return false
        return popup.isShowing && !Rectangle(popup.locationOnScreen, popup.size).contains(click.locationOnScreen)
    }

    /**
     * The user leaves the view: an open field is left for good, and the focus is not asked back from the dialog. This does
     * not wait for the focus to settle, because that can take until the dialog closes.
     */
    private fun leaveForDialog(current: Showing) {
        current.returnsFocus = false
        if (isFieldFocused) clearComposeFocus()
        settled(current)
    }

    /**
     * The menu closes before Swing returns the focus and before the chosen item runs, so both get their turn first. Queued
     * calls are what the platform recommends instead of its deprecated `doWhenFocusSettlesDown`.
     */
    private fun settleLater(current: Showing) {
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (showing === current && current.returnsFocus) returnFocus(current)
            application.invokeLater { settled(current) }
        }
    }

    /** Never takes the focus from a dialog or from another component. */
    private fun returnFocus(current: Showing) {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        if (owner != null && owner !is JRootPane && owner !== current.swingFocus) return
        current.swingFocus?.requestFocusInWindow()
        // The row may have scrolled away.
        runCatching { current.composeFocus?.requestFocus() }
    }

    private fun settled(current: Showing) {
        // A second menu can open before the first one has settled.
        if (showing !== current) return
        showing = null
        val left = heldBackFields.toList()
        heldBackFields.clear()
        left.forEach { it.menuSettled() }
        if (openField?.guard?.isFocused == false) openField = null
    }
}

/** Opens the menu of the focused row. Registered by [BreakpointMenuHandler] while that row has a mark. */
class ShowBreakpointMenuAction(private val menu: BreakpointMenuHandler) :
    DumbAwareAction(HexanaBundle.message("hexana.breakpoint.menu.show")) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = menu.target?.mark() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val target = menu.target ?: return
        menu.show(target.mark() ?: return, target.position(), target.density)
    }
}
