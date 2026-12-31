@file:OptIn(ExperimentalUnsignedTypes::class)

package org.jetbrains.hexana.dwarf

import kotlin.test.Test
import kotlin.test.assertEquals

/** [DwarfSourceLocationResolver] with the rows of a line program grouped by sequence. */
class DwarfLineSequencesTest {
    @Test
    fun `rows are grouped by sequence with its end address`() {
        val sequences = lineSequences(
            firstAddress = 0x10uL,
            rest = NEXT_ADDRESS_NEXT_LINE + endSequenceAt(0x13uL) + dwarfSetAddressProgram(0x20uL) + endSequenceAt(0x24uL),
        )

        assertEquals(listOf(0x13uL, 0x24uL), sequences.map { it.endOffset })
        assertEquals(
            listOf(listOf(0x10uL to 1, 0x11uL to 2), listOf(0x20uL to 1)),
            sequences.map { sequence -> sequence.rows.map { it.offset to it.line } },
        )
    }

    /** The end marker has an address, but it is not a row of the source. */
    @Test
    fun `rows do not contain the end marker`() {
        val rows = lineSequences(0x10uL, endSequenceAt(0x13uL)).single().rows

        assertEquals(listOf(false), rows.map { it.endSequence })
    }

    /** Linkers replace the address of a removed function by a tombstone. */
    @Test
    fun `a sequence can start at a tombstone`() {
        val sequences = lineSequences(0xffffffffuL, endSequenceAt(0x100000003uL) + dwarfSetAddressProgram(0x20uL) + endSequenceAt(0x24uL))

        assertEquals(listOf(0xffffffffuL, 0x20uL), sequences.map { it.rows.first().offset })
    }

    private fun lineSequences(firstAddress: ULong, rest: ByteArray): List<LineSequence> {
        val bytes = dwarf32V4LineTableWithAddress(firstAddress, programSuffix = rest)
        val section = DwarfLineSection(0, bytes.size, LineTableOnlyDwarfAccessor(null))
        val header = with(section) { bytes.scanLineTable().single() }
        val resolver = DwarfSourceLocationResolver(LineTableOnlyDwarfAccessor(section))
        return with(resolver) { bytes.lineSequences(header) }
    }

    private fun endSequenceAt(address: ULong): ByteArray =
        dwarfSetAddressProgram(address).dropLast(1).toByteArray() + byteArrayOf(0x00, 0x01, 0x01)

    private companion object {
        /** A special opcode with the line base -5, the line range 14 and the opcode base 2 of the header. */
        val NEXT_ADDRESS_NEXT_LINE = byteArrayOf(0x16)
    }
}
