package org.jetbrains.hexana.wasm.components

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.tests.resourceAsByteBuffer
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.sections.consumeUnsignedUInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Every checked-in component fixture decodes completely, with no entry lost.
 *
 * For every component section of every fixture (nested components included) the partial scan must report
 * no failure and decode exactly the number of entries the section's own `vec` count declares — which is
 * the per-section count `wasm-tools objdump` prints, so it is "no fewer than base" and "equal where base
 * had no failure" at once.
 */
class ComponentFixturesDecodeTest {

    private val fixtures = listOf(
        "component/add.component.wasm",
        "component/auth.wasm",
        "component/calculator.wasm",
        "component/composed.wasm",
        "component/greeter.wasm",
        "component/http-gateway.wasm",
        "component/logger.wasm",
        "component/cm-gaps/canon-all.wasm",
        "component/cm-gaps/core-types.wasm",
        "component/cm-gaps/value-bounds.wasm",
        "wasm-component-experiment-2/plugin_cat.wasm",
        "wasm-component-experiment-2/plugin_echo.wasm",
        "wasm-component-experiment-2/plugin_greet.wasm",
        "wasm-component-experiment-2/plugin_ls.wasm",
        "wasm-component-experiment-2/plugin_tee.wasm",
        "wasm-component-experiment-2/plugin_weather.wasm",
        "wasm-component-experiment-2/repl_logic_guest.wasm",
        "wasm-component-experiment-2/repl-api.wasm",
    )

    /** Top-level canon entry totals, from `wasm-tools objdump` ("canonical functions … N count" summed). */
    private val topLevelCanonCounts = mapOf(
        "component/add.component.wasm" to 1,
        "component/http-gateway.wasm" to 35,
        "component/cm-gaps/canon-all.wasm" to 40,
    )

    private class Totals { var canon = 0 }

    private fun CommonByteBuffer.declaredCount(contentOffset: Int): Int {
        position(contentOffset)
        return consumeUnsignedUInt().toInt()
    }

    private fun checkComponent(buffer: CommonByteBuffer, component: WasmComponent, where: String, totals: Totals?) {
        for (section in component.sections) {
            val at = "$where: ${section.name} section at 0x${section.sectionOffset.toString(16)}"
            when (section) {
                is WasmComponentTypesSection -> {
                    val (types, failure) = with(section) { buffer.scanTypesPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), types.size, at)
                }
                is WasmComponentImportSection -> {
                    val (imports, failure) = with(section) { buffer.scanPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), imports.size, at)
                }
                is WasmComponentExportSection -> {
                    val (exports, failure) = with(section) { buffer.scanPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), exports.size, at)
                }
                is WasmAliasSection -> {
                    val (aliases, failure) = with(section) { buffer.scanAliasesPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), aliases.size, at)
                }
                is WasmInstanceSection -> {
                    val (instances, failure) = with(section) { buffer.parseInstancesPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), instances.size, at)
                }
                is WasmCoreInstanceSection -> {
                    val instances = with(section) { buffer.parseCoreInstances() }
                    assertTrue(
                        instances.none { it is CorruptInstanceCoreExpression || it is UnknownInstanceCoreExpression },
                        at,
                    )
                    assertEquals(buffer.declaredCount(section.contentOffset), instances.size, at)
                }
                is WasmComponentCoreTypeSection -> {
                    val (types, failure) = with(section) { buffer.scanTypesPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), types.size, at)
                }
                is WasmCanonSection -> {
                    val (canons, failure) = with(section) { buffer.scanCanonsPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), canons.size, at)
                    totals?.let { it.canon += canons.size }
                }
                is WasmComponentStartSection -> {
                    val (start, failure) = with(section) { buffer.parseStartPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertNotNull(start, at)
                }
                is WasmValueSection -> {
                    val (values, failure) = with(section) { buffer.scanValuesPartial() }
                    assertNull(failure, "$at fails at $failure")
                    assertEquals(buffer.declaredCount(section.contentOffset), values.size, at)
                }
                is WasmComponentSection -> {
                    buffer.position(section.contentOffset)
                    val nestedBytes = ByteArray(section.contentSize)
                    buffer.get(nestedBytes, 0, section.contentSize)
                    val nestedBuffer = nestedBytes.toCommonByteBuffer()
                    val nested = assertIs<WasmParseSuccess>(WasmParser().parse(nestedBuffer), at).wasmModule
                    checkComponent(nestedBuffer, assertIs<WasmComponent>(nested, at), "$at (nested)", null)
                }
                else -> Unit
            }
        }
    }

    @Test
    fun `all component fixtures decode without failures`() = runTest(timeout = 3.minutes) {
        for (path in fixtures) {
            val buffer = resourceAsByteBuffer(path)
            val component = assertIs<WasmParseSuccess>(WasmParser().parse(buffer), path).wasmModule
            val wasmComponent = assertIs<WasmComponent>(component, path)
            assertTrue(wasmComponent.unresolvedSections.isEmpty(), "$path has unresolved sections")
            val totals = Totals()
            checkComponent(buffer, wasmComponent, path, totals)
            topLevelCanonCounts[path]?.let { assertEquals(it, totals.canon, "$path top-level canon entries") }
        }
    }

    /**
     * Component values as wasm-tools writes them, without the bound byte of Binary.md. Expected entries from
     * `value-bounds.wat`; the component keeps all its types, imports and exports.
     */
    @Test
    fun `value-bounds keeps every type import and export`() = runTest {
        val buffer = resourceAsByteBuffer("component/cm-gaps/value-bounds.wasm")
        val component = assertIs<WasmParseSuccess>(WasmParser().parse(buffer)).wasmModule as WasmComponent

        fun valueType(description: ComponentExternDescription?): ComponentValueType =
            assertIs<ValueBoundValue>(assertIs<ComponentExternValueBound>(description).bound).type

        val typesSection = component.sections.filterIsInstance<WasmComponentTypesSection>().single()
        val (types, typesFailure) = with(typesSection) { buffer.scanTypesPartial() }
        assertNull(typesFailure)
        assertEquals(6, types.size)
        val declarations = assertIs<ComponentType>(types[4]).cd
        assertEquals(2, declarations.size)
        val cv = assertIs<ComponentImportDeclaration>(declarations[0]).id
        assertEquals("cv", cv.importName)
        assertPrimitive(ComponentPrimitiveString, valueType(cv.ed))
        val cw = assertIs<ExportDeclaration>(assertIs<ComponentInstanceDeclaration>(declarations[1]).id)
        assertEquals("cw", cw.exportName)
        assertPrimitive(ComponentPrimitiveU32Type, valueType(cw.ed))
        val ix = assertIs<ExportDeclaration>(assertIs<ComponentInstanceType>(types[5]).cd.single())
        assertEquals("ix", ix.exportName)
        assertPrimitive(ComponentPrimitiveString, valueType(ix.ed))

        val importSection = component.sections.filterIsInstance<WasmComponentImportSection>().single()
        val (imports, importsFailure) = with(importSection) { buffer.scanPartial() }
        assertNull(importsFailure)
        assertEquals(listOf("v", "r", "f"), imports.map { it.importName })
        assertPrimitive(ComponentPrimitiveString, valueType(imports[0].externDescription))
        assertTypeIdx(2u, valueType(imports[1].externDescription))
        assertEquals(3u, assertIs<ComponentExternType>(imports[2].externDescription).idx)

        val exportSection = component.sections.filterIsInstance<WasmComponentExportSection>().single()
        val (exports, exportsFailure) = with(exportSection) { buffer.scanPartial() }
        assertNull(exportsFailure)
        assertEquals(listOf("w", "q"), exports.map { it.exportName })
        assertPrimitive(ComponentPrimitiveString, valueType(exports[0].externDescription))
        assertNull(exports[1].externDescription)
        assertEquals(listOf(0u, 1u), exports.map { it.sortIndex.index })
    }

    /**
     * Variant cases on real input. http-gateway.wasm has exactly 4 variants, all inside the instance types of its
     * WASI imports. Expected labels/types from `wasm-tools print --skeleton` (wasm-tools 1.245.1):
     * ```
     * wasi:io/streams    (type 4  (variant (case "last-operation-failed" 3) (case "closed")))
     * wasi:http/types    (type 20 (variant (case "DNS-timeout") (case "DNS-error" 11) … (case "internal-error" 8)))
     *                    (type 22 (variant (case "get") … (case "patch") (case "other" string)))
     *                    (type 32 (variant (case "invalid-syntax") (case "forbidden") (case "immutable")))
     * ```
     */
    @Test
    fun `http-gateway variants carry real labels`() = runTest {
        val buffer = resourceAsByteBuffer("component/http-gateway.wasm")
        val component = assertIs<WasmParseSuccess>(WasmParser().parse(buffer)).wasmModule as WasmComponent
        val variants = component.sections.filterIsInstance<WasmComponentTypesSection>().flatMap { section ->
            val (types, failure) = with(section) { buffer.scanTypesPartial() }
            assertNull(failure, "types section at 0x${section.sectionOffset.toString(16)} fails at $failure")
            types.filterIsInstance<ComponentInstanceType>().flatMap { it.cd.filterIsInstance<ComponentVariantType>() }
        }
        assertEquals(4, variants.size)

        val expected: List<List<Pair<String, Any?>>> = listOf(
            listOf("last-operation-failed" to 3, "closed" to null),
            listOf(
                "DNS-timeout" to null, "DNS-error" to 11, "destination-not-found" to null,
                "destination-unavailable" to null, "destination-IP-prohibited" to null,
                "destination-IP-unroutable" to null, "connection-refused" to null, "connection-terminated" to null,
                "connection-timeout" to null, "connection-read-timeout" to null, "connection-write-timeout" to null,
                "connection-limit-reached" to null, "TLS-protocol-error" to null, "TLS-certificate-error" to null,
                "TLS-alert-received" to 14, "HTTP-request-denied" to null, "HTTP-request-length-required" to null,
                "HTTP-request-body-size" to 18, "HTTP-request-method-invalid" to null,
                "HTTP-request-URI-invalid" to null, "HTTP-request-URI-too-long" to null,
                "HTTP-request-header-section-size" to 15, "HTTP-request-header-size" to 19,
                "HTTP-request-trailer-section-size" to 15, "HTTP-request-trailer-size" to 17,
                "HTTP-response-incomplete" to null, "HTTP-response-header-section-size" to 15,
                "HTTP-response-header-size" to 17, "HTTP-response-body-size" to 18,
                "HTTP-response-trailer-section-size" to 15, "HTTP-response-trailer-size" to 17,
                "HTTP-response-transfer-coding" to 8, "HTTP-response-content-coding" to 8,
                "HTTP-response-timeout" to null, "HTTP-upgrade-failed" to null, "HTTP-protocol-error" to null,
                "loop-detected" to null, "configuration-error" to null, "internal-error" to 8,
            ),
            listOf(
                "get" to null, "head" to null, "post" to null, "put" to null, "delete" to null,
                "connect" to null, "options" to null, "trace" to null, "patch" to null,
                "other" to ComponentPrimitiveString,
            ),
            listOf("invalid-syntax" to null, "forbidden" to null, "immutable" to null),
        )
        assertEquals(39, expected[1].size)
        variants.zip(expected).forEachIndexed { v, (variant, cases) ->
            assertEquals(cases.size, variant.variants.size, "case count of variant $v")
            variant.variants.zip(cases).forEach { (actual, case) -> assertCase(case.first, case.second, actual) }
        }
    }
}
