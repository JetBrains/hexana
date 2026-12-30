package org.jetbrains.hexana.graalvm

import org.graalvm.polyglot.Context
import org.jetbrains.hexana.graalwasm.disablePolyglotMultiReleaseCheck
import org.jetbrains.hexana.graalwasm.initWasmContext
import org.jetbrains.hexana.startTestJvm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit

/**
 * The Gradle test task sets the property on the command line, which would hide a missing call,
 * so every test starts without it.
 */
class WasmPolyglotPropertyTest {
    private var original: String? = null

    @Before
    fun clearProperty() {
        // Polyglot reads the property when it starts, once per JVM. If it started without the property here,
        // it would stay broken for every later test in this JVM.
        Context.newBuilder("wasm").build().close()
        original = System.clearProperty(PROPERTY)
    }

    @After
    fun restoreProperty() {
        val value = original
        if (value != null) System.setProperty(PROPERTY, value) else System.clearProperty(PROPERTY)
    }

    @Test
    fun helperSetsTheProperty() {
        disablePolyglotMultiReleaseCheck()
        assertEquals("true", System.getProperty(PROPERTY))
    }

    @Test
    fun helperKeepsAValueSetBefore() {
        System.setProperty(PROPERTY, "false")
        disablePolyglotMultiReleaseCheck()
        assertEquals("false", System.getProperty(PROPERTY))
    }

    @Test
    fun wasmContextSetsTheProperty() {
        initWasmContext().close()
        assertEquals("true", System.getProperty(PROPERTY))
    }

    @Test
    fun wasmContextKeepsAValueSetBefore() {
        System.setProperty(PROPERTY, "false")
        initWasmContext().close()
        assertEquals("false", System.getProperty(PROPERTY))
    }

    /** The IDE's class loader does not read multi-release jars, so there Polyglot starts only with the property set in time. */
    @Test
    fun wasmContextStartsInAFreshJvmWithTheClassLoaderOfTheIde() {
        // The class loader needs access to JDK internals, which the test JVM already has.
        val addOpens = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("--add-opens") }
        val child = startTestJvm(
            WasmContextChild::class.java.name,
            jvmArgs = addOpens + "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
        )
        try {
            // The JVM itself may print warnings to the same stream.
            val output = child.inputStream.bufferedReader().readLines()
            assertTrue("Polyglot did not start, output: $output", "started" in output)
            assertTrue("The child JVM did not end", child.waitFor(30, TimeUnit.SECONDS))
        } finally {
            child.destroyForcibly()
        }
    }

    private companion object {
        const val PROPERTY = "polyglotimpl.DisableMultiReleaseCheck"
    }
}

internal object WasmContextChild {
    @JvmStatic
    fun main(args: Array<String>) {
        initWasmContext().close()
        println("started")
    }
}
