package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.components.ComponentExternValueBound
import org.jetbrains.hexana.wasm.components.ComponentMapType
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveString
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveU32Type
import org.jetbrains.hexana.wasm.components.ComponentPrimitiveValueType
import org.jetbrains.hexana.wasm.components.ComponentSyncFuncResourceType
import org.jetbrains.hexana.wasm.components.ComponentUnionType
import org.jetbrains.hexana.wasm.components.ComponentValueIdxType
import org.jetbrains.hexana.wasm.components.LabelValueType
import org.jetbrains.hexana.wasm.components.ValueBoundType
import org.jetbrains.hexana.wasm.components.ValueBoundValue
import org.jetbrains.hexana.wasm.components.WasmCanonSection
import org.jetbrains.hexana.wasm.components.componentDefType
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The shared component WAT renderer for canon entries
 * (Binary.md `canon`, spec commit 96da1d4f) and the new defvaltypes.
 *
 * Canon entries are produced by decoding hand bytes through [WasmCanonSection.scanCanons],
 * so these tests pin decode + render together without assuming the model constructors.
 */
class WasmComponentWatTextTest {

    private val u32 = ComponentPrimitiveValueType(ComponentPrimitiveU32Type)
    private val string = ComponentPrimitiveValueType(ComponentPrimitiveString)

    /** Decodes one canon entry ([entry] = the bytes of `<canon>`) and renders it. */
    private fun renderCanon(vararg entry: Int): String {
        val content = byteArrayOf(0x01) + ByteArray(entry.size) { entry[it].toByte() }
        val section = WasmCanonSection(content.size, 0, content.size, 0)
        val canon = with(section) { content.toCommonByteBuffer().scanCanons() }.single()
        return componentCanonWat(canon)
    }

    // ---- componentCanonWat ----

    @Test
    fun lift_renders_core_func_options_in_encoded_order_and_type() {
        // canon ::= 0x00 0x00 f:<core:funcidx> opts:<opts> ft:<typeidx>
        //   f=0; opts = vec[ 03 00 (memory 0), 04 02 (realloc 2), 01 (string-encoding=utf16),
        //                    06 (async), 07 01 (callback 1) ]; ft=4
        assertEquals(
            "(canon lift (core func 0) (memory 0) (realloc 2) string-encoding=utf16 async (callback 1) (type 4))",
            renderCanon(0x00, 0x00, 0x00, 0x05, 0x03, 0x00, 0x04, 0x02, 0x01, 0x06, 0x07, 0x01, 0x04),
        )
    }

    @Test
    fun lower_renders_func_and_options() {
        // canon ::= 0x01 0x00 f:<funcidx> opts:<opts>; f=3; opts = [03 00 (memory 0), 00 (utf8)]
        assertEquals(
            "(canon lower (func 3) (memory 0) string-encoding=utf8)",
            renderCanon(0x01, 0x00, 0x03, 0x02, 0x03, 0x00, 0x00),
        )
    }

    @Test
    fun resource_new_renders_type() {
        // canon ::= 0x02 rt:<typeidx>
        assertEquals("(canon resource.new (type 0))", renderCanon(0x02, 0x00))
    }

    @Test
    fun stream_read_renders_type_and_options() {
        // canon ::= 0x0f t:<typeidx> opts:<opts>; t=2; opts = [06 (async), 03 00 (memory 0)]
        assertEquals("(canon stream.read (type 2) async (memory 0))", renderCanon(0x0f, 0x02, 0x02, 0x06, 0x03, 0x00))
    }

    @Test
    fun task_return_renders_result() {
        // canon ::= 0x09 rs:<resultlist> opts:<opts>; resultlist ::= 0x00 t:<valtype> (u32 = 0x79); opts = []
        assertEquals("(canon task.return (result u32))", renderCanon(0x09, 0x00, 0x79, 0x00))
    }

    @Test
    fun context_get_renders_valtype_and_slot() {
        // canon ::= 0x0a 0x7f i:<u32>   (context.get i32 i)
        assertEquals("(canon context.get i32 0)", renderCanon(0x0a, 0x7f, 0x00))
    }

    @Test
    fun waitable_set_wait_renders_memory() {
        // canon ::= 0x20 0x00 m:<core:memidx>   (0x00 = the vestigial cancellable byte)
        assertEquals("(canon waitable-set.wait (memory 0))", renderCanon(0x20, 0x00, 0x00))
    }

    @Test
    fun subtask_cancel_renders_async() {
        // canon ::= 0x06 async?:<async?>   (0x01 = async)
        assertEquals("(canon subtask.cancel async)", renderCanon(0x06, 0x01))
    }

    @Test
    fun thread_spawn_indirect_renders_shared_type_and_table() {
        // canon ::= 0x41 sh?:<sh?> ft:<core:typeidx> tbl:<core:tableidx>; sh=0x01, ft=1, tbl=0
        assertEquals(
            "(canon thread.spawn-indirect shared (core type 1) (table 0))",
            renderCanon(0x41, 0x01, 0x01, 0x00),
        )
    }

    @Test
    fun backpressure_inc_renders_bare_name() {
        // canon ::= 0x24
        assertEquals("(canon backpressure.inc)", renderCanon(0x24))
    }

    // ---- componentDefTypeWat for map, union and resource ----

    @Test
    fun map_type_renders_key_and_value() {
        assertEquals("(map string u32)", componentDefTypeWat(ComponentMapType(string, u32)))
    }

    @Test
    fun map_type_decoded_from_bytes_renders() {
        // defvaltype ::= 0x63 k:<valtype> v:<valtype>   (string = 0x73, u32 = 0x79)
        val type = byteArrayOf(0x63, 0x73, 0x79).toCommonByteBuffer().componentDefType()
        assertEquals("(map string u32)", componentDefTypeWat(type))
    }

    @Test
    fun union_type_renders_cases() {
        val union = ComponentUnionType(listOf(LabelValueType("a", u32), LabelValueType("b", string)))
        assertEquals("(union (case \"a\" u32) (case \"b\" string))", componentDefTypeWat(union))
    }

    @Test
    fun union_type_decoded_from_bytes_renders() {
        // defvaltype ::= 0x62 vec(<labelvaltype>); labelvaltype ::= l:<label'> t:<valtype>
        val type = byteArrayOf(0x62, 0x02, 0x01, 0x61, 0x79, 0x01, 0x62, 0x73).toCommonByteBuffer().componentDefType()
        assertEquals("(union (case \"a\" u32) (case \"b\" string))", componentDefTypeWat(type))
    }

    @Test
    fun resource_without_dtor_renders_rep_only() {
        assertEquals("(resource (rep i32))", componentDefTypeWat(ComponentSyncFuncResourceType(null, 0x7f)))
    }

    @Test
    fun resource_renders_rep_from_model_and_dtor_when_present() {
        // rep 0x7e = i64: the rep must come from the model, not a hard-coded i32
        assertEquals(
            "(resource (rep i64) (dtor (func 5)))",
            componentDefTypeWat(ComponentSyncFuncResourceType(5u, 0x7e)),
        )
    }

    @Test
    fun resource_decoded_without_dtor_has_no_dtor_clause() {
        // resourcetype ::= 0x3f t:<core:valtype> f?:<core:funcidx>?   (0x00 = no dtor)
        val type = byteArrayOf(0x3f, 0x7f, 0x00).toCommonByteBuffer().componentDefType()
        assertEquals("(resource (rep i32))", componentDefTypeWat(type))
    }

    // ---- component values: table label and WAT text ----

    @Test
    fun value_equal_to_another_value_renders_eq() {
        // valuebound ::= 0x00 i:<valueidx>   (eq i): i is a value index, not a type index
        val equal = ComponentExternValueBound(ValueBoundType(0u))
        assertEquals("Extern(Value(Eq(0)))", componentExternDescriptionLabel(equal))
        assertEquals("(value (eq 0))", componentExternDescriptionWat(equal))
    }

    @Test
    fun value_of_a_type_renders_the_type() {
        val typed = ComponentExternValueBound(ValueBoundValue(string))
        assertEquals("Extern(Value(Value(String)))", componentExternDescriptionLabel(typed))
        assertEquals("(value string)", componentExternDescriptionWat(typed))
    }

    @Test
    fun value_of_an_indexed_type_renders_the_type_index() {
        // valuebound ::= 0x01 t:<valtype>; valtype ::= i:<typeidx>   (value i): i is a type index
        val indexed = ComponentExternValueBound(ValueBoundValue(ComponentValueIdxType(2u)))
        assertEquals("Extern(Value(Value(Type(2))))", componentExternDescriptionLabel(indexed))
        assertEquals("(value $#type2)", componentExternDescriptionWat(indexed))
    }
}
