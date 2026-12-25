package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveCharType
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveString
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveU32Type
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveValueType
import org.jetbrains.hexana.wasm.components.ComponentValueIdxType
import org.jetbrains.hexana.wasm.components.fullName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ComponentResolveUtilTest {

    private val charType = ComponentPrimitiveValueType(ComponentPrimitiveCharType)
    private val stringType = ComponentPrimitiveValueType(ComponentPrimitiveString)
    private val u32Type = ComponentPrimitiveValueType(ComponentPrimitiveU32Type)

    // -----------------------------------------------------------------------
    // isSingleUnicodeCharacter
    // -----------------------------------------------------------------------

    @Test
    fun singleUnicodeCharacterAcceptsBmpCharAndSpace() {
        assertTrue(isSingleUnicodeCharacter("x"))
        assertTrue(isSingleUnicodeCharacter(" "))
    }

    @Test
    fun singleUnicodeCharacterAcceptsSurrogatePair() {
        assertTrue(isSingleUnicodeCharacter("🚀")) // rocket emoji
    }

    @Test
    fun singleUnicodeCharacterRejectsEmptyAndMultiChar() {
        assertFalse(isSingleUnicodeCharacter(""))
        assertFalse(isSingleUnicodeCharacter("ab"))
        assertFalse(isSingleUnicodeCharacter("🚀x"))
        // Lone or reversed surrogates are not a valid code point
        assertFalse(isSingleUnicodeCharacter("\uDE80\uD83D"))
    }

    // -----------------------------------------------------------------------
    // formatComponentArgWave
    // -----------------------------------------------------------------------

    @Test
    fun formatWaveQuotesCharValues() {
        assertEquals("'x'", formatComponentArgWave("x", charType))
        assertEquals("' '", formatComponentArgWave(" ", charType))
        assertEquals("""'\''""", formatComponentArgWave("'", charType))
        assertEquals("""'\\'""", formatComponentArgWave("\\", charType))
    }

    @Test
    fun formatWaveQuotesStringValues() {
        assertEquals("\"hello world\"", formatComponentArgWave("hello world", stringType))
        assertEquals("\"\"", formatComponentArgWave("", stringType))
        assertEquals(""""he\"ll\\o"""", formatComponentArgWave("he\"ll\\o", stringType))
    }

    @Test
    fun formatWavePassesOtherTypesBare() {
        assertEquals("42", formatComponentArgWave("42", u32Type))
        assertEquals("red", formatComponentArgWave("red", ComponentValueIdxType(0u)))
    }

    // -----------------------------------------------------------------------
    // Components with an entry that cannot be decoded
    // -----------------------------------------------------------------------

    @Test
    fun wasiCliRunExportNextToBrokenImportCannotRun() {
        assertFalse(hasWasiCliRunExport(partialComponent(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT)))
    }

    /** Only the imports decide: starting a component resolves its dependencies from them. */
    @Test
    fun wasiCliRunExportOfComponentWithCompleteImportsCanRun() {
        assertTrue(hasWasiCliRunExport(partialComponent(PartialComponentSamples.RUN_READABLE)))
        assertTrue(hasWasiCliRunExport(partialComponent(PartialComponentSamples.RUN_WITH_BROKEN_EXPORT)))
        assertTrue(hasWasiCliRunExport(partialComponent(PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT)))
    }

    @Test
    fun wasiCliRunExportIsNotReportedForBrokenExportSectionWithoutIt() {
        assertFalse(hasWasiCliRunExport(partialComponent(PartialComponentSamples.EXPORTS)))
    }

    @Test
    fun functionNextToBrokenImportCannotRun() {
        val component = partialComponent(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT)
        assertFalse(canRunComponentFunction(component.exports.single { it.fullName == "g" }, component))
    }

    @Test
    fun onlyTheFunctionOfComponentWithBrokenNestedComponentCanRun() {
        val component = partialComponent(PartialComponentSamples.NESTED)
        val runnable = component.exports.associate { it.fullName to canRunComponentFunction(it, component) }
        assertEquals(mapOf("f2" to true, "i2" to false), runnable)
    }

    @Test
    fun readableComponentRunsTheSameFunctionsAsBefore() {
        val component = partialComponent(PartialComponentSamples.SOUND)
        for (export in component.exports) {
            assertEquals(isComponentFunctionExport(export, component), canRunComponentFunction(export, component), export.fullName)
        }
    }

    @Test
    fun functionsAndInstancesWithFunctionOfReadableComponentCanRun() {
        val component = partialComponent(readableComponentWithInstances())
        assertEquals(emptyList(), component.parseProblems)
        val expected = mapOf("f2" to true, "i0" to true, "i1" to false, "i2" to true, "i3" to false)
        assertEquals(expected, component.exports.associate { it.fullName to isComponentFunctionExport(it, component) })
        assertEquals(expected, component.exports.associate { it.fullName to canRunComponentFunction(it, component) })
    }

    @Test
    fun noExportNextToBrokenImportCanRun() {
        val expected = mapOf("wasi:cli/run@0.2.0" to false, "g" to false)
        assertEquals(expected, runnableExports(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT))
    }

    @Test
    fun exportsOfReadableComponentCanRun() {
        val expected = mapOf("wasi:cli/run@0.2.0" to true, "g" to true)
        assertEquals(expected, runnableExports(PartialComponentSamples.RUN_READABLE))
    }

    @Test
    fun wasiCliRunExportNextToBrokenExportCanRun() {
        val expected = mapOf("wasi:cli/run@0.2.0" to true)
        assertEquals(expected, runnableExports(PartialComponentSamples.RUN_WITH_BROKEN_EXPORT))
        assertEquals(expected, runnableExports(PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT))
    }

    @Test
    fun instanceOfBrokenNestedComponentCannotRun() {
        assertEquals(mapOf("f2" to true, "i2" to false), runnableExports(PartialComponentSamples.NESTED))
    }

    /** The answer of [canRunComponentExport] for each readable export. */
    private fun runnableExports(bytes: ByteArray): Map<String, Boolean> {
        val component = partialComponent(bytes)
        return decodedComponentExports(component).entries.associate { it.exportName to canRunComponentExport(it, component) }
    }

    /**
     * A component that can be read in full: function type 0, import `f` (function 0) and two nested components.
     * Nested component 0 exports the function `h`, nested component 1 exports only the type `t`.
     * Exports: `f2` = function 0, `i0` and `i1` = instances of nested components 0 and 1,
     * `i2` and `i3` = instances made of inline exports, the function `k` and the type `t`.
     */
    private fun readableComponentWithInstances(): ByteArray {
        val header = "00 61 73 6d 0d 00 01 00 "
        val functionType = "07 05 01 40 00 01 00 "
        val functionImport = "0a 06 01 00 01 66 01 00 "
        val hex = header + functionType + functionImport +
            "04 20 " + header + functionType + functionImport + "0b 07 01 00 01 68 01 00 00 " +
            "04 18 " + header + functionType + "0b 07 01 00 01 74 03 00 00 " +
            "05 15 04 " + "00 00 00 " + "00 01 00 " + "01 01 00 01 6b 01 00 " + "01 01 00 01 74 03 00 " +
            "0b 24 05 " + "00 02 66 32 01 00 00 " + "00 02 69 30 05 00 00 " + "00 02 69 31 05 01 00 " +
            "00 02 69 32 05 02 00 " + "00 02 69 33 05 03 00"
        return hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun partialComponent(bytes: ByteArray) = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())
}
