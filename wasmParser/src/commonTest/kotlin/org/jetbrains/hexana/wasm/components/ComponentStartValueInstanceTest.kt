package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Start (section 9), value (section 12) and component instance sections. */
class ComponentStartValueInstanceTest {

    /**
     * `start ::= f:<funcidx> arg*:vec(<valueidx>) r:<u32>`.
     * ```
     * 09 05                 section 9, 5 bytes   (offsets 0..1)
     * 00 02 00 01 01        (start (func 0) (value 0) (value 1) (result (value)))   (offsets 2..6)
     * ```
     */
    @Test
    fun `start section decodes`() {
        val data = bytes(0x09, 0x05, 0x00, 0x02, 0x00, 0x01, 0x01)
        val section = WasmComponentStartSection(7, 0, 5, 2)
        val start = assertNotNull(with(section) { data.buffer().parseStart() })
        assertEquals(0u, start.funcIndex)
        assertEquals(listOf(0u, 1u), start.args)
        assertEquals(1u, start.resultCount)
        assertEquals(2, start.offset)
        assertEquals(5, start.size)
        val (partial, failure) = with(section) { data.buffer().parseStartPartial() }
        assertNull(failure)
        assertEquals(listOf(0u, 1u), assertNotNull(partial).args)
    }

    /** A truncated start entry reports the entry offset and no start. */
    @Test
    fun `truncated start section reports its offset`() {
        // 09 03 | 00 02 00 : two args declared, one present, no result count
        val data = bytes(0x09, 0x03, 0x00, 0x02, 0x00)
        val section = WasmComponentStartSection(5, 0, 3, 2)
        val (start, failure) = with(section) { data.buffer().parseStartPartial() }
        assertNull(start)
        assertEquals(2, failure)
        assertNull(with(section) { data.buffer().parseStart() })
    }

    /**
     * A component with a type section (7) and a value section (12).
     * `value ::= t:<valtype> len:<core:u32> v:<val(t)>`.
     * ```
     * 00 61 73 6d 0d 00 01 00   component header            (0..7)
     * 07 02 01 79               section 7: 1 type, u32       (8..11)
     * 0c 09                     section 12, 9 bytes          (12..13)
     * 02                        2 values                     (14)
     * 79 01 2a                  (value u32 42)   entry 15, payload 17..17
     * 73 03 02 68 69            (value string "hi") entry 18, payload 20..22
     * ```
     */
    @Test
    fun `value section uses id 12 and decodes headers`() {
        assertEquals(12.toByte(), WasmValueSection.SECTION_ID)
        val data = bytes(
            0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00,
            0x07, 0x02, 0x01, 0x79,
            0x0c, 0x09, 0x02, 0x79, 0x01, 0x2a, 0x73, 0x03, 0x02, 0x68, 0x69,
        )
        val buffer = data.buffer()
        val component = assertIs<WasmParseSuccess>(WasmParser().parse(buffer)).wasmModule as WasmComponent
        assertTrue(component.unresolvedSections.isEmpty())
        assertIs<WasmComponentTypesSection>(component.sections[0])
        assertIs<WasmValueSection>(component.sections[1])
        assertNotNull(component.typesSection)
        val valueSection = component.valueSection.single()

        val (values, failure) = with(valueSection) { buffer.scanValuesPartial() }
        assertNull(failure)
        assertEquals(2, values.size)
        val first = values[0]
        assertEquals(15, first.offset)
        assertEquals(3, first.size)
        assertPrimitive(ComponentPrimitiveU32Type, first.type)
        assertEquals(17, first.payloadOffset)
        assertEquals(1, first.payloadSize)
        val second = values[1]
        assertEquals(18, second.offset)
        assertEquals(5, second.size)
        assertPrimitive(ComponentPrimitiveString, second.type)
        assertEquals(20, second.payloadOffset)
        assertEquals(3, second.payloadSize)
        assertEquals(2, with(valueSection) { buffer.scanValues() }.size)
    }

    /** A value whose `len` overruns the section keeps the prefix and reports the entry offset. */
    @Test
    fun `value payload overrunning the section is reported`() {
        // 02 | 79 01 2a | 79 09 00 : second entry claims 9 payload bytes, only 1 remains
        val content = bytes(0x02, 0x79, 0x01, 0x2a, 0x79, 0x09, 0x00)
        val section = WasmValueSection(content.size, 0, content.size, 0)
        val (values, failure) = with(section) { content.buffer().scanValuesPartial() }
        assertEquals(1, values.size)
        assertEquals(4, failure)
    }

    /**
     * An unknown `instanceexpr` tag stops the scan; `parseInstances` returns the prefix only.
     * ```
     * 03            3 instances
     * 00 00 00      (instance (instantiate 0))       offset 1
     * 07            unknown tag                        offset 4
     * 00 00 00      would decode as a valid instance, but must not be reported
     * ```
     */
    @Test
    fun `instance section stops at unknown tag`() {
        val content = bytes(0x03, 0x00, 0x00, 0x00, 0x07, 0x00, 0x00, 0x00)
        val section = instanceSection(content)
        val (prefix, failure) = with(section) { content.buffer().parseInstancesPartial() }
        assertEquals(1, prefix.size)
        assertEquals(4, failure)
        val instances = with(section) { content.buffer().parseInstances() }
        assertEquals(1, instances.size)
        assertIs<ComponentInstanceExpression>(instances[0])
    }
}
