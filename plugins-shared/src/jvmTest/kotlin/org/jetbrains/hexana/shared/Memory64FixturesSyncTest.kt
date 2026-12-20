package org.jetbrains.hexana.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * The inline hex in [Memory64Fixtures] equals the committed wasmParser
 * fixture files byte for byte. Fails when someone regenerates a fixture and forgets the inline copy.
 */
class Memory64FixturesSyncTest {

    private fun fixture(name: String): ByteArray {
        val file = File("../wasmParser/src/commonTest/resources/memory64/$name")
        assertTrue(file.exists(), "fixture must exist: ${file.absolutePath}")
        return file.readBytes()
    }

    @Test
    fun `limits copy matches the wasmParser fixture`() =
        assertContentEquals(fixture("memory64-limits.wasm"), Memory64Fixtures.LIMITS)

    @Test
    fun `memarg copy matches the wasmParser fixture`() =
        assertContentEquals(fixture("memory64-memarg.wasm"), Memory64Fixtures.MEMARG)

    @Test
    fun `stack copy matches the wasmParser fixture`() =
        assertContentEquals(fixture("memory64-stack.wasm"), Memory64Fixtures.STACK)

    @Test
    fun `imported copy matches the wasmParser fixture`() =
        assertContentEquals(fixture("memory64-imported.wasm"), Memory64Fixtures.IMPORTED)

    @Test
    fun `table64 dispatch copy matches the wasmParser fixture`() =
        assertContentEquals(fixture("table64-dispatch.wasm"), Memory64Fixtures.TABLE64_DISPATCH)
}
