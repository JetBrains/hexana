package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.wasm.sections.WasmParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The value case of `externtype` (Binary.md at 96da1d4f): `0x02 b:<valuebound>`,
 * `valuebound ::= 0x00 i:<valueidx> | 0x01 t:<valtype>`.
 *
 * wasm-tools 1.245.1 leaves the bound byte out and writes `0x02 t:<valtype>` (the "short form" below).
 * Hand-written bytes, because wasm-tools cannot write the specification form.
 */
class ComponentValueBoundTest {

    /** `(import "f" (func (type 3)))`: the entry after the value, which shows that the reader stays in step. */
    private val funcImport = bytesOf(0x00, "f", 0x01, 0x03).toInts()

    private fun ByteArray.toInts() = IntArray(size) { this[it].toInt() and 0xff }

    private fun ints(vararg b: Int): IntArray = b

    private fun boundOf(description: ComponentExternDescription?): ValueBound =
        assertIs<ComponentExternValueBound>(description).bound

    private fun assertStringValue(description: ComponentExternDescription?) =
        assertPrimitive(ComponentPrimitiveString, assertIs<ValueBoundValue>(boundOf(description)).type)

    /**
     * Decodes an import section with the value import `a`, whose bytes after `0x02` are [bound], and [funcImport].
     * Checks that both entries decode and that `f` is intact, and returns the bound of `a`.
     */
    private fun importedBound(vararg bound: Int): ValueBound {
        val content = bytesOf(0x02, 0x00, "a", 0x02, bound, funcImport)
        val section = importSection(content)
        val where = "bound ${bound.joinToString(" ") { it.toString(16) }}"
        val (imports, failure) = with(section) { content.buffer().scanPartial() }
        assertNull(failure, "$where fails at $failure")
        assertEquals(listOf("a", "f"), imports.map { it.importName }, where)
        assertEquals(4 + bound.size, imports[0].size, where)
        assertEquals(3u, assertIs<ComponentExternType>(imports[1].externDescription, where).idx, where)
        assertEquals(2, with(section) { content.buffer().scan() }.size, where)
        return boundOf(imports[0].externDescription)
    }

    // ---- specification form ----

    /** `02 01 73` = (value string), `02 01 02` = (value (type 2)). */
    @Test
    fun `specification form of a typed value decodes`() {
        assertPrimitive(ComponentPrimitiveString, assertIs<ValueBoundValue>(importedBound(0x01, 0x73)).type)
        assertTypeIdx(2u, assertIs<ValueBoundValue>(importedBound(0x01, 0x02)).type)
    }

    /** `02 00 05` = (value (eq 5)). */
    @Test
    fun `specification form of an equal value decodes`() {
        assertEquals(5u, assertIs<ValueBoundType>(importedBound(0x00, 0x05)).idx)
    }

    // ---- short form ----

    /** `02 73` = (value string), `02 64` = (value error-context), `02 7f` = (value bool). */
    @Test
    fun `short form with a primitive type decodes`() {
        assertPrimitive(ComponentPrimitiveString, assertIs<ValueBoundValue>(importedBound(0x73)).type)
        assertPrimitive(ComponentPrimitiveErrorContext, assertIs<ValueBoundValue>(importedBound(0x64)).type)
        assertPrimitive(ComponentPrimitiveBoolType, assertIs<ValueBoundValue>(importedBound(0x7f)).type)
    }

    /** `02 02`, `02 3f` (the largest one-byte index) and `02 80 01` (index 128). */
    @Test
    fun `short form with a type index from 2 decodes`() {
        assertTypeIdx(2u, assertIs<ValueBoundValue>(importedBound(0x02)).type)
        assertTypeIdx(63u, assertIs<ValueBoundValue>(importedBound(0x3f)).type)
        assertTypeIdx(128u, assertIs<ValueBoundValue>(importedBound(0x80, 0x01)).type)
    }

    /**
     * Known limit: `02 00` and `02 01` always begin a specification bound, so the short form with type index 0 or 1
     * takes the first byte of the next entry and the reader runs out of step.
     * ```
     * 02                 2 imports
     * 00 01 61 02 00     (import "a" (value (type 0))), short form      offset 1
     * 00 01 66 01 03     (import "f" (func (type 3)))                   offset 6
     * ```
     * `a` swallows the byte at offset 6, and the entry that then starts at offset 7 cannot be read.
     */
    @Test
    fun `short form with type index 0 or 1 is read as a specification bound`() {
        fun scan(index: Int): ValueBound {
            val content = bytesOf(0x02, 0x00, "a", 0x02, index, funcImport)
            val (imports, failure) = with(importSection(content)) { content.buffer().scanPartial() }
            assertEquals(listOf("a"), imports.map { it.importName })
            assertEquals(7, failure)
            return boundOf(imports.single().externDescription)
        }
        assertEquals(0u, assertIs<ValueBoundType>(scan(0x00)).idx)
        assertTypeIdx(0u, assertIs<ValueBoundValue>(scan(0x01)).type)
    }

    /**
     * Known limit: the same misreading can fit the bytes, and then nothing reports it.
     * ```
     * 02                          2 types
     * 42 01 04 00 01 78 02 00     (instance (export "x" (value (type 0)))), short form
     * 70 7d                       (list u8)
     * ```
     * The reader takes `70` as value index 112 and decodes the remaining `7d` as the type `u8`.
     */
    @Test
    fun `short form with type index 0 can be misread without a failure`() {
        val content = bytesOf(0x02, 0x42, 0x01, 0x04, 0x00, "x", 0x02, 0x00, 0x70, 0x7d)
        val (types, failure) = with(typesSection(content)) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(2, types.size)
        val export = assertIs<ExportDeclaration>(assertIs<ComponentInstanceType>(types[0]).cd.single())
        assertEquals(112u, assertIs<ValueBoundType>(boundOf(export.ed)).idx)
        assertPrimitive(ComponentPrimitiveU8Type, types[1])
    }

    // ---- malformed bounds ----

    /**
     * Bytes that begin neither a bound nor a `valtype`; the message names the byte and its own offset.
     * ```
     * 01                                1 import
     * 00 0c 61 .. 6c 02 <byte>          (import "abcdefghijkl" (value ..)), <byte> at offset 0x10
     * ```
     */
    @Test
    fun `unsupported bound byte is reported with its offset`() {
        for (byte in listOf(0x40, 0x63, 0x65, 0x72)) {
            val content = bytesOf(0x01, 0x00, "abcdefghijkl", 0x02, byte, 0x00, 0x00)
            val section = importSection(content)
            val e = assertFailsWith<WasmParseException> { with(section) { content.buffer().scan() } }
            assertEquals("Unsupported component value bound 0x${byte.toString(16)} at offset 0x10", e.message)
            val (imports, failure) = with(section) { content.buffer().scanPartial() }
            assertEquals(0, imports.size)
            assertEquals(1, failure)
        }
    }

    /** `02 01` ends the section. The `73` after it belongs to the next section and must not complete the entry. */
    @Test
    fun `bound cut off by the section end is reported at the entry start`() {
        val content = bytesOf(0x01, 0x00, "a", 0x02, 0x01)
        val data = content + bytes(0x73, 0x00)
        val (imports, failure) = with(importSection(content)) { data.buffer().scanPartial() }
        assertEquals(0, imports.size)
        assertEquals(1, failure)
    }

    // ---- the other users of the same reader ----

    /**
     * ```
     * 02                              2 exports
     * 00 01 77 02 00 01 02 <bound>    (export "w" (value 0) (value string))
     * 00 01 71 02 01 00               (export "q" (value 1))
     * ```
     */
    private fun checkExportType(bound: IntArray) {
        val content = bytesOf(0x02, 0x00, "w", 0x02, 0x00, 0x01, 0x02, bound, 0x00, "q", 0x02, 0x01, 0x00)
        val (exports, failure) = with(exportSection(content)) { content.buffer().scanPartial() }
        assertNull(failure)
        assertEquals(listOf("w", "q"), exports.map { it.exportName })
        assertStringValue(exports[0].externDescription)
        assertEquals(ComponentSortIndex(ComponentSort.Value, 1u), exports[1].sortIndex)
        assertNull(exports[1].externDescription)
    }

    /**
     * ```
     * 02                              2 types
     * 41 03                           component type, 3 declarations
     * 03 00 02 63 76 02 <bound>       (import "cv" (value string))
     * 04 00 02 63 77 02 <bound>       (export "cw" (value string))
     * 04 00 01 66 01 03               (export "f" (func (type 3)))
     * 70 79                           (list u32)
     * ```
     */
    private fun checkComponentType(bound: IntArray) {
        val content = bytesOf(
            0x02, 0x41, 0x03, 0x03, 0x00, "cv", 0x02, bound, 0x04, 0x00, "cw", 0x02, bound, 0x04, funcImport, 0x70, 0x79,
        )
        val (types, failure) = with(typesSection(content)) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(2, types.size)
        val declarations = assertIs<ComponentType>(types[0]).cd
        assertEquals(3, declarations.size)
        val import = assertIs<ComponentImportDeclaration>(declarations[0]).id
        assertEquals("cv", import.importName)
        assertStringValue(import.ed)
        val export = assertIs<ExportDeclaration>(assertIs<ComponentInstanceDeclaration>(declarations[1]).id)
        assertEquals("cw", export.exportName)
        assertStringValue(export.ed)
        val func = assertIs<ExportDeclaration>(assertIs<ComponentInstanceDeclaration>(declarations[2]).id)
        assertEquals(3u, assertIs<ComponentExternType>(func.ed).idx)
        assertPrimitive(ComponentPrimitiveU32Type, assertIs<ComponentListType>(types[1]).elementType)
    }

    /**
     * ```
     * 02                              2 types
     * 42 02                           instance type, 2 declarations
     * 04 00 02 69 78 02 <bound>       (export "ix" (value string))
     * 04 00 01 66 01 03               (export "f" (func (type 3)))
     * 70 79                           (list u32)
     * ```
     */
    private fun checkInstanceType(bound: IntArray) {
        val content = bytesOf(0x02, 0x42, 0x02, 0x04, 0x00, "ix", 0x02, bound, 0x04, funcImport, 0x70, 0x79)
        val (types, failure) = with(typesSection(content)) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(2, types.size)
        val exports = assertIs<ComponentInstanceType>(types[0]).cd.map { assertIs<ExportDeclaration>(it) }
        assertEquals(listOf("ix", "f"), exports.map { it.exportName })
        assertStringValue(exports[0].ed)
        assertEquals(3u, assertIs<ComponentExternType>(exports[1].ed).idx)
        assertPrimitive(ComponentPrimitiveU32Type, assertIs<ComponentListType>(types[1]).elementType)
    }

    @Test
    fun `specification form decodes in exports and in declarations`() {
        checkExportType(ints(0x01, 0x73))
        checkComponentType(ints(0x01, 0x73))
        checkInstanceType(ints(0x01, 0x73))
    }

    @Test
    fun `short form decodes in the type of an export`() = checkExportType(ints(0x73))

    @Test
    fun `short form decodes in the declarations of a component type`() = checkComponentType(ints(0x73))

    @Test
    fun `short form decodes in the declarations of an instance type`() = checkInstanceType(ints(0x73))
}
