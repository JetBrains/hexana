package org.jetbrains.hexana.mcp.scripting

import org.graalvm.polyglot.Context
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals

/** The IDE no longer sets the property at start, so each script context must do it before Polyglot starts. */
class PolyglotPropertyTest {
    private var original: String? = null

    @Before
    fun clearProperty() {
        original = System.clearProperty(PROPERTY)
    }

    @After
    fun restoreProperty() {
        val value = original
        if (value != null) System.setProperty(PROPERTY, value) else System.clearProperty(PROPERTY)
    }

    @Test
    fun scriptContextSetsTheProperty() {
        scriptContext().close()
        assertEquals("true", System.getProperty(PROPERTY))
    }

    @Test
    fun scriptContextKeepsAValueSetBefore() {
        System.setProperty(PROPERTY, "false")
        scriptContext().close()
        assertEquals("false", System.getProperty(PROPERTY))
    }

    @Test
    fun suiteContextSetsTheProperty() {
        suiteContext().close()
        assertEquals("true", System.getProperty(PROPERTY))
    }

    @Test
    fun suiteContextKeepsAValueSetBefore() {
        System.setProperty(PROPERTY, "false")
        suiteContext().close()
        assertEquals("false", System.getProperty(PROPERTY))
    }

    private fun scriptContext(): Context = HexanaScriptRunner().buildScriptContext()

    private fun suiteContext(): Context {
        val root = Files.createTempDirectory("hexana-polyglot-property")
        return HexanaSuiteRunner().buildSuiteContext(SuiteModuleFileSystem(listOf(root), libRoot = null, cwd = root))
    }

    private companion object {
        const val PROPERTY = "polyglotimpl.DisableMultiReleaseCheck"
    }
}
