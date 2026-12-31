package org.jetbrains.hexana.debugger

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.impl.XDebuggerUtilImpl
import org.jetbrains.concurrency.Promise
import org.junit.Test

/** Where Hexana offers breakpoints of its own when language plugins have a type too. */
class NativeBreakpointTypeTest : NativeDebugTestCase() {
    private val withoutType = object : FakeProvider() {}
    private val withType = object : FakeProvider() {}.apply { lineType = OwnLineType::class.java }

    private fun hexanaOffers(file: VirtualFile, line: Int = 1) = lineType().canPutAt(file, line, project)

    @Test
    fun offersWhereProviderHasNoType() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        registerProvider(withoutType)
        assertTrue(hexanaOffers(source))
        assertFalse("a line that nobody claims", hexanaOffers(source, 0))
    }

    @Test
    fun hexanaIsSilentInLinesOfOwnType() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        val other = virtualFile(writeSource("main.other"))
        registerProvider(withType)
        registerProvider(object : FakeProvider() {
            override fun canPutLineBreakpoint(file: VirtualFile, line: Int, project: Project) = file.extension == "other"
        })
        assertFalse("the type is not registered", hexanaOffers(source))
        registerLineType(OwnLineType())
        assertFalse(hexanaOffers(source))
        assertFalse("a line that nobody claims", hexanaOffers(source, 0))
        assertTrue("a line of another provider", hexanaOffers(other))
    }

    @Test
    fun ownTypeWinsInSharedLine() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        registerProvider(withType)
        registerProvider(withoutType)
        assertFalse(hexanaOffers(source))
    }

    @Test
    fun ownTypeWinsInSharedLineWhenItComesLast() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        registerProvider(withoutType)
        assertTrue(hexanaOffers(source))
        registerProvider(withType)
        assertFalse(hexanaOffers(source))
    }

    @Test
    fun throwingProviderDoesNotHideOthers() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        registerProvider(object : FakeProvider() {
            override fun lineBreakpointType(): Class<out XLineBreakpointType<*>> = error("lineBreakpointType is broken")
        })
        val messages = logged {
            assertFalse("only a broken provider", hexanaOffers(source))
            registerProvider(withoutType)
            assertTrue(hexanaOffers(source))
            registerProvider(withType)
            assertFalse(hexanaOffers(source))
        }
        assertTrue("the exception is not in the log: $messages", messages.any { "lineBreakpointType is broken" in it })
    }

    /** A click in the gutter. */
    @Test
    fun oneDotInTheLine() {
        assumeSupportedSystem()
        registerProvider(withType)
        registerLineType(OwnLineType())
        val source = virtualFile(writeSource())
        val project = openProject()

        // The public method does not say when it is done, and a second toggle before that adds nothing and removes nothing.
        val util = XDebuggerUtil.getInstance() as XDebuggerUtilImpl
        fun toggle() {
            val done = util.toggleAndReturnLineBreakpoint(project, source, 1, false)
            waitUntil("the toggle does not end") { done.state != Promise.State.PENDING }
        }

        toggle()
        val breakpoint = lineBreakpoints(project).single()
        assertEquals(OwnLineType::class.java, breakpoint.type.javaClass)
        assertEquals(source.url to 1, breakpoint.fileUrl to breakpoint.line)

        toggle()
        assertEquals(emptyList<Any>(), lineBreakpoints(project))
    }
}
