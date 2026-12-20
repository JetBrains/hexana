package org.jetbrains.hexana.wasm.components

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.tests.resourceAsByteBuffer
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.sections.WasmGlobalType
import org.jetbrains.hexana.wasm.sections.WasmI32Type
import org.jetbrains.hexana.wasm.sections.WasmI64Type
import org.jetbrains.hexana.wasm.sections.WasmMemType
import org.jetbrains.hexana.wasm.sections.WasmOpenI32Limits
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSectionFunctionTypeRecord
import org.jetbrains.hexana.wasm.sections.WasmTypeIndexExternalType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Core type section: `core:deftype ::= rt:<core:rectype> | 0x00 0x50 x* ct | mt:<core:moduletype>`,
 * `core:moduletype ::= 0x50 vec(<core:moduledecl>)`, `core:exportdecl ::= n t:<core:externtype>`.
 *
 * Fixture `component/cm-gaps/core-types.wasm` (source `core-types.wat`, wasm-tools 1.245.1). `wasm-tools dump`:
 * ```
 *  0x8 | 03 34       | core type section
 *  0xa | 04          | 4 count
 *  0xb | 60 00 00    | [core type 0] func [] -> []
 *  0xe | 00 50 00 60 00 00 | [core type 1] sub (non-final) func [] -> []
 * 0x14 | 60 01 7f 01 7e    | [core type 2] func [i32] -> [i64]
 * 0x19 | 50 06 ...         | [core type 3] Module([Type(func), Import(m.f func 0), Type(func [i32]),
 *                          |   Export mem memory 1, Export g global i32, Export h func 0])
 * ```
 */
class ComponentCoreTypeSectionTest {

    @Test
    fun `core type section decodes functype, sub and module types`() = runTest {
        val buffer = resourceAsByteBuffer("component/cm-gaps/core-types.wasm")
        val parsed = assertIs<WasmParseSuccess>(WasmParser().parse(buffer))
        val component = parsed.wasmModule as WasmComponent
        val section = component.coreTypesSection.single()
        val (types, failure) = with(section) { buffer.scanTypesPartial() }
        assertNull(failure)
        assertEquals(4, types.size)

        val t0 = assertIs<WasmSectionFunctionTypeRecord>(types[0])
        assertEquals(0x0b, t0.offset)
        assertTrue(t0.params.isEmpty())
        assertTrue(t0.retTypes.isEmpty())

        val t1 = assertIs<WasmSectionFunctionTypeRecord>(types[1])
        assertFalse(t1.isFinal, "0x00 0x50 prefix is a non-final sub type")
        assertTrue(t1.params.isEmpty())

        val t2 = assertIs<WasmSectionFunctionTypeRecord>(types[2])
        assertEquals(listOf(WasmI32Type), t2.params)
        assertEquals(listOf(WasmI64Type), t2.retTypes)

        val module = assertIs<WasmComponentCoreModuleType>(types[3])
        assertEquals(6, module.list.size)

        val d0 = assertIs<ComponentCoreModuleTypeDeclaration>(module.list[0])
        assertIs<WasmSectionFunctionTypeRecord>(d0.t)

        val d1 = assertIs<ComponentCoreModuleImportDeclaration>(module.list[1])
        assertEquals("m", d1.i.prefix)
        assertEquals("f", d1.i.name)
        assertEquals(WasmTypeIndexExternalType(0), d1.i.type)

        val d2 = assertIs<ComponentCoreModuleTypeDeclaration>(module.list[2])
        assertEquals(listOf(WasmI32Type), assertIs<WasmSectionFunctionTypeRecord>(d2.t).params)

        val mem = assertIs<ComponentCoreModuleExportDeclaration>(module.list[3])
        assertEquals("mem", mem.name)
        assertEquals(WasmMemType(WasmOpenI32Limits(1)), mem.type)

        val global = assertIs<ComponentCoreModuleExportDeclaration>(module.list[4])
        assertEquals("g", global.name)
        assertEquals(WasmGlobalType(WasmI32Type, false), global.type)

        val func = assertIs<ComponentCoreModuleExportDeclaration>(module.list[5])
        assertEquals("h", func.name)
        assertEquals(WasmTypeIndexExternalType(0), func.type)
    }

    /** A module-type `0x01` declaration is a `core:rectype`, never a nested module type. */
    @Test
    fun `module type rejects nested module type declaration`() {
        // 01 | 50 01 01 50 00 : module type whose single decl is (type (module))
        val content = bytes(0x01, 0x50, 0x01, 0x01, 0x50, 0x00)
        val (types, failure) = with(coreTypeSection(content)) { content.buffer().scanTypesPartial() }
        assertTrue(types.isEmpty())
        assertEquals(1, failure)
    }

    /**
     * A module type whose `core:exportdecl` carries an extern type kind outside `0x00..0x04` cannot be decoded.
     * The scan keeps the entries before it and reports the module type's entry offset; decoding the entry
     * directly is a [WasmParseException], like every other malformed component entry.
     */
    @Test
    fun `module type export declaration with unknown extern type kind is a parse failure`() {
        val content = coreTypesWithSecondExport(0xff, 0x00)
        val (types, failure) = with(coreTypeSection(content)) { content.buffer().scanTypesPartial() }
        assertEquals(1, types.size, "the function type before the bad module type is kept")
        assertIs<WasmSectionFunctionTypeRecord>(types[0])
        assertEquals(MODULE_TYPE_OFFSET, failure)

        val buffer = content.buffer()
        buffer.position(MODULE_TYPE_OFFSET)
        assertFailsWith<WasmParseException> { buffer.componentCoreType() }
    }

    /** Control for the test above: the same bytes with a valid `global i32` extern type decode completely. */
    @Test
    fun `module type export declaration with known extern type kind decodes`() {
        val content = coreTypesWithSecondExport(0x03, 0x7f, 0x00)
        val (types, failure) = with(coreTypeSection(content)) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(2, types.size)
        val module = assertIs<WasmComponentCoreModuleType>(types[1])
        val exports = module.list.map { assertIs<ComponentCoreModuleExportDeclaration>(it) }
        assertEquals(listOf("m", "x"), exports.map { it.name })
        assertEquals(WasmMemType(WasmOpenI32Limits(1)), exports[0].type)
        assertEquals(WasmGlobalType(WasmI32Type, false), exports[1].type)
    }

    private companion object {
        const val MODULE_TYPE_OFFSET = 4

        /**
         * ```
         * 02                         | 2 core types
         * 60 00 00                   | [offset 1] func [] -> []
         * 50 02                      | [offset 4] module type, 2 declarations
         *   03 01 6d 02 00 01        |   export "m" (memory 1)
         *   03 01 78 <externtype>    |   export "x" <externtype>
         * ```
         */
        fun coreTypesWithSecondExport(vararg externType: Int): ByteArray = bytesOf(
            0x02,
            0x60, 0x00, 0x00,
            0x50, 0x02,
            0x03, "m", 0x02, 0x00, 0x01,
            0x03, "x", externType,
        )
    }
}
