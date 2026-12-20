package org.jetbrains.hexana.wasm.components

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * `nameattributes` (Binary.md 96da1d4f), component instance inline exports and the core sort `tag`.
 * ```
 * nameattributes ::= 0x00 len en | 0x01 len en | 0x02 len en a*:vec(<attribute>)
 * attribute      ::= 0x00 len in (implements) | 0x01 len s (version-suffix) | 0x02 n:<name> (external-id)
 * ```
 */
class ComponentNameAttributesTest {

    /**
     * `0x01` is a plain name (no version string follows).
     * ```
     * 02                    2 imports
     * 01 03 "a:b"  05 00    import "a:b" (instance 0)
     * 01 01 "c"    01 07    import "c"   (func (type 7))
     * ```
     */
    @Test
    fun `name discriminator 0x01 is a plain name`() {
        val content = bytesOf(0x02, 0x01, "a:b", 0x05, 0x00, 0x01, "c", 0x01, 0x07)
        val (imports, failure) = with(importSection(content)) { content.buffer().scanPartial() }
        assertNull(failure)
        assertEquals(listOf("a:b", "c"), imports.map { it.importName })
        assertNull(imports[0].version)
        assertNull(imports[1].version)
        assertEquals(0u, assertIs<ComponentExternInstance>(imports[0].externDescription).idx)
        assertEquals(7u, assertIs<ComponentExternType>(imports[1].externDescription).idx)
    }

    /**
     * Import section with a `0x02` name carrying all three attributes.
     * ```
     * 02
     * 02 05 "a:b/c" 03                 name "a:b/c", 3 attributes
     *    00 05 "x:y/z"                 (implements "x:y/z")
     *    01 05 "1.2.3"                 (version-suffix "1.2.3")
     *    02 02 "id"                    (external-id "id")
     *    01 07                         (func (type 7))
     * 00 01 "q" 05 02                  import "q" (instance 2)
     * ```
     */
    @Test
    fun `name attributes 0x02 decode implements, version-suffix and external-id in imports`() {
        val content = bytesOf(
            0x02,
            0x02, "a:b/c", 0x03, 0x00, "x:y/z", 0x01, "1.2.3", 0x02, "id", 0x01, 0x07,
            0x00, "q", 0x05, 0x02,
        )
        val (imports, failure) = with(importSection(content)) { content.buffer().scanPartial() }
        assertNull(failure)
        assertEquals(2, imports.size)
        val first = imports[0]
        assertEquals("a:b/c", first.importName)
        assertEquals("x:y/z", first.implements)
        assertEquals("1.2.3", first.version)
        assertEquals("id", first.externalId)
        assertEquals(7u, assertIs<ComponentExternType>(first.externDescription).idx)
        val second = imports[1]
        assertEquals("q", second.importName)
        assertNull(second.implements)
        assertNull(second.version)
        assertNull(second.externalId)
        assertEquals(2u, assertIs<ComponentExternInstance>(second.externDescription).idx)
    }

    /**
     * Export section.
     * ```
     * 02
     * 02 01 "e" 01 01 01 "v"   01 03   00    name "e" (version-suffix "v"), (func 3), no externtype
     * 00 01 "f"                01 04   00    name "f", (func 4)
     * ```
     */
    @Test
    fun `name attributes 0x02 decode in exports`() {
        val content = bytesOf(
            0x02,
            0x02, "e", 0x01, 0x01, "v", 0x01, 0x03, 0x00,
            0x00, "f", 0x01, 0x04, 0x00,
        )
        val (exports, failure) = with(exportSection(content)) { content.buffer().scanPartial() }
        assertNull(failure)
        assertEquals(listOf("e", "f"), exports.map { it.exportName })
        assertEquals("v", exports[0].version)
        assertNull(exports[0].implements)
        assertNull(exports[0].externalId)
        assertEquals(ComponentSort.Func, exports[0].sortIndex.sort)
        assertEquals(3u, exports[0].sortIndex.index)
        assertNull(exports[0].externDescription)
        assertNull(exports[1].version)
        assertEquals(4u, exports[1].sortIndex.index)
    }

    /**
     * `exportdecl` in an instance type and `importdecl` in a component type use `nameattributes`.
     * ```
     * 03                                       3 types
     * 42 01 04 02 01 "h" 01 00 05 "p:q/r" 01 00   (instance (export "h" (implements "p:q/r") (func (type 0))))
     * 41 01 03 02 01 "i" 01 02 02 "zz"    05 00   (component (import "i" (external-id "zz") (instance 0)))
     * 79                                          u32 (proves the stream stayed in sync)
     * ```
     */
    @Test
    fun `name attributes 0x02 decode in instance and component type declarations`() {
        val content = bytesOf(
            0x03,
            0x42, 0x01, 0x04, 0x02, "h", 0x01, 0x00, "p:q/r", 0x01, 0x00,
            0x41, 0x01, 0x03, 0x02, "i", 0x01, 0x02, "zz", 0x05, 0x00,
            0x79,
        )
        val (types, failure) = with(typesSection(content)) { content.buffer().scanTypesPartial() }
        assertNull(failure)
        assertEquals(3, types.size)

        val instance = assertIs<ComponentInstanceType>(types[0])
        val export = assertIs<ExportDeclaration>(instance.cd.single())
        assertEquals("h", export.exportName)
        assertEquals("p:q/r", export.implements)
        assertNull(export.versionSuffix)
        assertNull(export.externalId)
        assertEquals(0u, assertIs<ComponentExternType>(export.ed).idx)

        val component = assertIs<ComponentType>(types[1])
        val import = assertIs<ComponentImportDeclaration>(component.cd.single()).id
        assertEquals("i", import.importName)
        assertEquals("zz", import.externalId)
        assertNull(import.implements)
        assertNull(import.versionSuffix)
        assertEquals(0u, assertIs<ComponentExternInstance>(import.ed).idx)

        assertPrimitive(ComponentPrimitiveU32Type, types[2])
    }

    /** The shared reader: 0x00, 0x01 and 0x02 forms; unknown discriminator or attribute throws. */
    @Test
    fun `componentExternName reads every nameattributes form`() {
        assertEquals("n", bytesOf(0x00, "n").buffer().componentExternName().name)
        assertEquals("n", bytesOf(0x01, "n").buffer().componentExternName().name)
        val full = bytesOf(0x02, "n", 0x01, 0x01, "@2").buffer().componentExternName()
        assertEquals("n", full.name)
        assertEquals("@2", full.versionSuffix)
        kotlin.test.assertFailsWith<org.jetbrains.hexana.wasm.sections.WasmParseException> {
            bytesOf(0x03, "n").buffer().componentExternName()
        }
        kotlin.test.assertFailsWith<org.jetbrains.hexana.wasm.sections.WasmParseException> {
            bytesOf(0x02, "n", 0x01, 0x07, "x").buffer().componentExternName()
        }
    }

    /**
     * `instanceexpr ::= 0x01 e*:vec(<inlineexport>)`, `inlineexport ::= na:<nameattributes> si:<sortidx>`.
     * ```
     * 02                  2 instances
     * 01 01 00 01 "f" 01 00     (instance (export "f" (func 0)))
     * 01 01 00 01 "g" 01 01     (instance (export "g" (func 1)))
     * ```
     */
    @Test
    fun `component instance inline export reads nameattributes`() {
        val content = bytesOf(
            0x02,
            0x01, 0x01, 0x00, "f", 0x01, 0x00,
            0x01, 0x01, 0x00, "g", 0x01, 0x01,
        )
        val (instances, failure) = with(instanceSection(content)) { content.buffer().parseInstancesPartial() }
        assertNull(failure)
        assertEquals(2, instances.size)
        val first = assertIs<FuncInstanceInlineExport>(assertIs<InlineInstanceExpression>(instances[0]).e.single())
        assertEquals("f", first.name)
        assertEquals(0u, first.index)
        val second = assertIs<FuncInstanceInlineExport>(assertIs<InlineInstanceExpression>(instances[1]).e.single())
        assertEquals("g", second.name)
        assertEquals(1u, second.index)
    }

    /**
     * `core:sort 0x04 => tag`.
     * ```
     * 01             1 core instance
     * 01 02          inline exports, 2 entries
     * 01 "t" 04 00   (export "t" (tag 0))
     * 01 "m" 02 01   (export "m" (memory 1))
     * ```
     */
    @Test
    fun `core sort tag decodes`() {
        val content = bytesOf(0x01, 0x01, 0x02, "t", 0x04, 0x00, "m", 0x02, 0x01)
        val instances = with(coreInstanceSection(content)) { content.buffer().parseCoreInstances() }
        val inline = assertIs<InlineInstanceCoreExpression>(instances.single())
        val tag = assertIs<TagInlineCoreExpression>(inline.e[0])
        assertEquals("t", tag.name)
        assertEquals(0u, tag.index)
        val memory = assertIs<MemoryInlineCoreExpression>(inline.e[1])
        assertEquals(1u, memory.index)
        assertEquals(ComponentCoreSort.Tag, bytes(0x04).buffer().let { with(ComponentCoreInstance) { it.componentCoreSort() } })
    }
}
