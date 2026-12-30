package org.jetbrains.hexana.wasm

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.dwarf.DwarfStrOffsetsSection
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class WasmDwarfAccessorTest {

    @Test
    fun findsTheStringOffsetsOfDwarf5() = runTest {
        val content = byteArrayOf(8, 0, 0, 0, 5, 0, 0, 0, 1, 2, 3, 4)
        val bytes = moduleWithCustomSection(".debug_str_offsets", content)

        val offsets = assertIs<DwarfStrOffsetsSection>(accessor(bytes).section(".debug_str_offsets"))
        assertEquals(bytes.size - content.size, offsets.contentOffset)
        assertEquals(content.size, offsets.contentSize)
        assertEquals(offsets.contentOffset, accessor(bytes).debugStrOffsetsSection()?.contentOffset)
    }

    @Test
    fun hasNoStringOffsetsWithoutTheSection() = runTest {
        assertNull(accessor(moduleWithCustomSection(".debug_other", byteArrayOf(1))).debugStrOffsetsSection())
    }

    private suspend fun accessor(bytes: ByteArray): WasmDwarfAccessor {
        val parsed = assertIs<WasmParseSuccess>(WasmParser().parse(bytes.toCommonByteBuffer()))
        return WasmDwarfAccessor(assertIs<BaseModule>(parsed.wasmModule))
    }

    private fun moduleWithCustomSection(name: String, content: ByteArray): ByteArray {
        val nameBytes = name.encodeToByteArray()
        val header = byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0)
        val section = byteArrayOf(0, (1 + nameBytes.size + content.size).toByte(), nameBytes.size.toByte())
        return header + section + nameBytes + content
    }
}
