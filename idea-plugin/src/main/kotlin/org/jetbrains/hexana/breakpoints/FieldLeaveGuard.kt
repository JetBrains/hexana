package org.jetbrains.hexana.breakpoints

/**
 * Decides when a text field counts as left, which is when its edit is written. [onLeave] runs at once on a normal loss of
 * the focus. While the breakpoint menu shows, the loss is held back until [menuSettled], and forgotten if the focus returns.
 */
class FieldLeaveGuard(private val isMenuShowing: () -> Boolean, private val onLeave: () -> Unit) {
    internal var isFocused = false
        private set
    private var isLossHeldBack = false

    /** The first call can report that the field is not focused yet. That is not a loss. */
    fun focusChanged(focused: Boolean) {
        if (focused) {
            isFocused = true
            isLossHeldBack = false
        } else if (isFocused) {
            isFocused = false
            if (isMenuShowing()) isLossHeldBack = true else onLeave()
        }
    }

    /** The menu is closed, and the focus is where it stays. */
    fun menuSettled() {
        if (!isLossHeldBack) return
        isLossHeldBack = false
        onLeave()
    }
}
