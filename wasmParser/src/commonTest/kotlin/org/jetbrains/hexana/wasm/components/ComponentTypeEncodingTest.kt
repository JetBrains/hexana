package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.wasm.sections.WasmParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Component type-section encodings, Binary.md at 96da1d4f.
 * Hand-written bytes; the production is in the comment of every case.
 */
class ComponentTypeEncodingTest {

    /**
     * `defvaltype ::= 0x71 case*:vec(<case>)`, `case ::= l:<labellit> t?:<valtype>? 0x00`.
     * ```
     * 71 03            variant, 3 cases
     * 01 61 01 79 00   "a" (some u32) 0x00
     * 01 62 00 00      "b" none 0x00
     * 01 63 01 73 00   "c" (some string) 0x00
     * ```
     */
    @Test
    fun `variant cases decode label, optional type and trailing zero`() {
        val data = bytes(0x71, 0x03, 0x01, 0x61, 0x01, 0x79, 0x00, 0x01, 0x62, 0x00, 0x00, 0x01, 0x63, 0x01, 0x73, 0x00)
        val buffer = data.buffer()
        val variant = assertIs<ComponentVariantType>(buffer.componentDefType())
        assertEquals(3, variant.variants.size)
        assertCase("a", ComponentPrimitiveU32Type, variant.variants[0])
        assertCase("b", null, variant.variants[1])
        assertCase("c", ComponentPrimitiveString, variant.variants[2])
        assertEquals(data.size, buffer.position(), "the trailing 0x00 of every case must be consumed")
    }

    /**
     * A case type index that needs two LEB bytes must not desync the following type.
     * ```
     * 71 01 01 61 01 80 01 00   variant { "a" (some type 128) 0x00 }
     * 70 79                      list u32   (next defvaltype)
     * ```
     */
    @Test
    fun `variant case with two-byte type index stays in sync`() {
        val data = bytes(0x71, 0x01, 0x01, 0x61, 0x01, 0x80, 0x01, 0x00, 0x70, 0x79)
        val buffer = data.buffer()
        val variant = assertIs<ComponentVariantType>(buffer.componentDefType())
        assertEquals(1, variant.variants.size)
        assertCase("a", 128, variant.variants[0])
        assertEquals(8, buffer.position())
        val list = assertIs<ComponentListType>(buffer.componentDefType())
        assertPrimitive(ComponentPrimitiveU32Type, list.elementType)
        assertEquals(data.size, buffer.position())
    }

    /** `<T>? ::= 0x00 | 0x01 t`; any other option byte is malformed. */
    @Test
    fun `option byte other than 0 or 1 is rejected`() {
        // 66 02 7d : stream with option byte 0x02
        assertFailsWith<WasmParseException> { bytes(0x66, 0x02, 0x7d).buffer().componentDefType() }
        // 65 03 79 : future with option byte 0x03
        assertFailsWith<WasmParseException> { bytes(0x65, 0x03, 0x79).buffer().componentDefType() }
        // 6a 05 79 00 : result whose ok option byte is 0x05
        assertFailsWith<WasmParseException> { bytes(0x6a, 0x05, 0x79, 0x00).buffer().componentDefType() }
        // 6a 00 05 79 : result whose error option byte is 0x05
        assertFailsWith<WasmParseException> { bytes(0x6a, 0x00, 0x05, 0x79).buffer().componentDefType() }
    }

    /** The option byte polarity is right (0x00 = absent, 0x01 = present). */
    @Test
    fun `stream future and result option bytes keep their meaning`() {
        val stream = assertIs<ComponentStreamType>(bytes(0x66, 0x01, 0x7d).buffer().componentDefType())
        assertPrimitive(ComponentPrimitiveU8Type, stream.stream)
        val empty = assertIs<ComponentStreamType>(bytes(0x66, 0x00).buffer().componentDefType())
        assertNull(empty.stream)
        // 6a 01 79 00 : result<u32>
        val result = assertIs<ComponentResultType>(bytes(0x6a, 0x01, 0x79, 0x00).buffer().componentDefType())
        assertPrimitive(ComponentPrimitiveU32Type, result.result)
        assertNull(result.error)
    }

    /**
     * `resourcetype ::= 0x3f t:<core:valtype> f?:<core:funcidx>?`.
     * `3f 7f 00` = (resource (rep i32)) without dtor.
     */
    @Test
    fun `resource without dtor has null dtor`() {
        val data = bytes(0x3f, 0x7f, 0x00)
        val buffer = data.buffer()
        val resource = assertIs<ComponentSyncFuncResourceType>(buffer.componentDefType())
        assertNull(resource.funcIdx)
        assertEquals(0x7f.toByte(), resource.rep)
        assertEquals(data.size, buffer.position())
    }

    /** `3f 7f 01 05` = (resource (rep i32) (dtor (func 5))), followed by `79` (u32). */
    @Test
    fun `resource with dtor consumes option`() {
        val buffer = bytes(0x3f, 0x7f, 0x01, 0x05, 0x79).buffer()
        val resource = assertIs<ComponentSyncFuncResourceType>(buffer.componentDefType())
        assertEquals(5u, resource.funcIdx)
        assertEquals(4, buffer.position())
        assertIs<ComponentPrimitiveValueType>(buffer.componentDefType())
    }

    /** The rep is a core valtype (`7f 7e 7d 7c`); `3f 7e 00` = (resource (rep i64)). */
    @Test
    fun `resource rep core valtype is kept`() {
        val resource = assertIs<ComponentSyncFuncResourceType>(bytes(0x3f, 0x7e, 0x00).buffer().componentDefType())
        assertEquals(0x7e.toByte(), resource.rep)
        assertNull(resource.funcIdx)
        assertFailsWith<WasmParseException> { bytes(0x3f, 0x70, 0x00).buffer().componentDefType() }
    }

    /**
     * Map (`0x63 k v`) and union (`0x62 vec(<labelvaltype>)`) defvaltypes, inside a type section.
     * ```
     * 02                       2 types
     * 63 73 79                 (map string u32)            🗺️
     * 62 02 01 61 79 01 62 73  (union (case "a" u32) (case "b" string))  💍
     * ```
     */
    @Test
    fun `map and union defvaltypes decode`() {
        val content = bytes(0x02, 0x63, 0x73, 0x79, 0x62, 0x02, 0x01, 0x61, 0x79, 0x01, 0x62, 0x73)
        val section = typesSection(content)
        val (types, failure) = with(section) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(2, types.size)
        val map = assertIs<ComponentMapType>(types[0])
        assertPrimitive(ComponentPrimitiveString, map.key)
        assertPrimitive(ComponentPrimitiveU32Type, map.value)
        val union = assertIs<ComponentUnionType>(types[1])
        assertEquals(listOf("a", "b"), union.cases.map { it.label })
        assertPrimitive(ComponentPrimitiveU32Type, union.cases[0].value)
        assertPrimitive(ComponentPrimitiveString, union.cases[1].value)
    }

    /** `resultlist ::= 0x00 t | 0x01 0x00`; `40 00 01 05` has 0x05 where 0x00 is required. */
    @Test
    fun `resultlist 0x01 requires 0x00`() {
        assertFailsWith<WasmParseException> { bytes(0x40, 0x00, 0x01, 0x05).buffer().componentDefType() }
        // 40 00 01 00 : (func) with no result stays valid
        val func = assertIs<ComponentFunctionType>(bytes(0x40, 0x00, 0x01, 0x00).buffer().componentDefType())
        assertEquals(ComponentVoidType, func.ret)
    }

    /** `typebound ::= 0x00 i | 0x01`; an unknown discriminator is a WasmParseException, not an ISE. */
    @Test
    fun `unknown type bound discriminator is a parse exception`() {
        assertFailsWith<WasmParseException> { bytes(0x07).buffer().typeBound() }
    }
}
