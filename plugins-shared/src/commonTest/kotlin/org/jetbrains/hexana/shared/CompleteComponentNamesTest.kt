package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Only a component that was read completely has names, so that a dependency never comes from a part of a list. */
class CompleteComponentNamesTest {

    private fun names(bytes: ByteArray): ComponentNames? = readCompleteComponentNames(bytes.toCommonByteBuffer())

    private fun assertNames(imports: List<String>, exports: List<String>, bytes: ByteArray) {
        val names = assertNotNull(names(bytes))
        assertEquals(imports, names.imports)
        assertEquals(exports, names.exports)
    }

    @Test
    fun `sound components have both lists`() {
        assertNames(listOf("x:y/f"), listOf("wasi:cli/run@0.2.0"), RunNeighbourSamples.CONSUMER)
        assertNames(emptyList(), listOf("x:y/f"), RunNeighbourSamples.PROVIDER)
        assertNames(listOf("a", "b"), listOf("a2", "b2", "c2"), PartialComponentSamples.SOUND)
    }

    @Test
    fun `component with an unreadable entry has no names`() {
        assertNull(names(PartialComponentSamples.EXPORTS), "E")
        assertNull(names(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT), "R")
        assertNull(names(RunNeighbourSamples.UNKNOWN_EXPORT_SORT), "U")
    }

    @Test
    fun `component with a cut section has no names`() {
        assertNull(names(RunNeighbourSamples.HALF_COPIED), "H")
        assertNull(names(RunNeighbourSamples.PROVIDER.copyOf(RunNeighbourSamples.PROVIDER.size - 1)), "cut in the last custom section")
    }

    @Test
    fun `undecodable custom section name does not matter`() {
        assertNames(emptyList(), listOf("f"), RunNeighbourSamples.BAD_CUSTOM_SECTION_NAME)
    }

    @Test
    fun `core module has no component names`() {
        assertNull(names(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)))
    }
}
