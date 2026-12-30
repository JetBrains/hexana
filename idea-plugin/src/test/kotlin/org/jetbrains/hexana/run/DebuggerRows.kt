package org.jetbrains.hexana.run

import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.Icon

/** The rows that the Variables view shows for this frame, or an error if it shows one. */
internal fun XStackFrame.variables(): XValueChildrenList {
    val children = CompletableFuture<XValueChildrenList>()
    computeChildren(object : XCompositeNode {
        override fun addChildren(list: XValueChildrenList, last: Boolean) {
            children.complete(list)
        }

        override fun setErrorMessage(errorMessage: String) {
            children.completeExceptionally(AssertionError(errorMessage))
        }

        override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = setErrorMessage(errorMessage)

        @Deprecated("Deprecated in Java")
        override fun tooManyChildren(remaining: Int) = Unit
        override fun setAlreadySorted(alreadySorted: Boolean) = Unit
        override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
    })
    return children.get(30, TimeUnit.SECONDS)
}

/** The rows of the Variables view as `name = value`. */
internal fun XStackFrame.variableRows(): List<String> = variables().run { List(size()) { "${getName(it)} = ${getValue(it).text()}" } }

/** The row of this frame in the Frames view. */
internal fun XStackFrame.title(): String {
    val text = StringBuilder()
    customizePresentation(object : ColoredTextContainer {
        override fun append(fragment: String, attributes: SimpleTextAttributes) {
            text.append(fragment)
        }
    })
    return text.toString()
}

internal fun XExecutionStack.frames(): List<XStackFrame> {
    val frames = CompletableFuture<List<XStackFrame>>()
    computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
        override fun addStackFrames(stackFrames: MutableList<out XStackFrame>, last: Boolean) {
            frames.complete(stackFrames.toList())
        }

        override fun errorOccurred(errorMessage: String) {
            frames.completeExceptionally(AssertionError(errorMessage))
        }
    })
    return frames.get(30, TimeUnit.SECONDS)
}

private fun XValue.text(): String {
    val text = CompletableFuture<String>()
    computePresentation(object : XValueNode {
        override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
            text.complete(value)
        }

        override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
            text.completeExceptionally(AssertionError("unexpected presentation: $presentation"))
        }

        override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
    }, XValuePlace.TREE)
    return text.get(30, TimeUnit.SECONDS)
}
