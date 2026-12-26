package org.jetbrains.hexana.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The skipped-files warning: the same text in both products. */
class DependencySearchMessageTest {

    private fun message(imports: List<String>, files: List<String>, roots: List<String> = listOf("/work")): String? =
        skippedFilesMessage(DependencySearch(emptyMap(), imports, files), roots)

    @Test
    fun `nothing to say without an open import or without a skipped file`() {
        assertNull(message(emptyList(), emptyList()))
        assertNull(message(listOf("x:y/f"), emptyList()))
        assertNull(message(emptyList(), listOf("/work/broken.wasm")))
    }

    @Test
    fun `one import and one file`() {
        assertEquals(
            "No component was found that exports 'x:y/f'. Skipped because it could not be read completely: broken.wasm. " +
                "Starting without this import.",
            message(listOf("x:y/f"), listOf("/work/broken.wasm")),
        )
    }

    @Test
    fun `several imports and files`() {
        assertEquals(
            "No component was found that exports 'x:y/f', 'x:y/g'. Skipped because they could not be read completely: " +
                "broken.wasm, sub/e.wasm. Starting without these imports.",
            message(listOf("x:y/f", "x:y/g"), listOf("/work/broken.wasm", "/work/sub/e.wasm")),
        )
    }

    @Test
    fun `imports and files are counted separately`() {
        assertEquals(
            "No component was found that exports 'x:y/f'. Skipped because they could not be read completely: " +
                "1.wasm, 2.wasm. Starting without this import.",
            message(listOf("x:y/f"), listOf("/work/1.wasm", "/work/2.wasm")),
        )
        assertEquals(
            "No component was found that exports 'x:y/f', 'x:y/g'. Skipped because it could not be read completely: " +
                "1.wasm. Starting without these imports.",
            message(listOf("x:y/f", "x:y/g"), listOf("/work/1.wasm")),
        )
    }

    @Test
    fun `exactly at the limits everything is named`() {
        assertEquals(
            "No component was found that exports 'a:b/c', 'a:b/d', 'a:b/e'. Skipped because they could not be read " +
                "completely: 1.wasm, 2.wasm, 3.wasm, 4.wasm, 5.wasm. Starting without these imports.",
            message(listOf("a:b/c", "a:b/d", "a:b/e"), (1..5).map { "/work/$it.wasm" }),
        )
    }

    @Test
    fun `over the limits the rest is a number`() {
        assertEquals(
            "No component was found that exports 'a:b/c', 'a:b/d', 'a:b/e' and 2 more. Skipped because they could not be " +
                "read completely: 1.wasm, 2.wasm, 3.wasm, 4.wasm, 5.wasm and 12 more. Starting without these imports.",
            message(listOf("a:b/c", "a:b/d", "a:b/e", "a:b/f", "a:b/g"), (1..17).map { "/work/$it.wasm" }),
        )
    }

    @Test
    fun `file outside every scan root keeps its absolute path`() {
        val files = listOf("/other/e.wasm", "/work2/e.wasm", "/lib/sub/e.wasm")
        val text = assertNotNull(message(listOf("x:y/f"), files, roots = listOf("/work", "/lib")))
        assertEquals("/other/e.wasm, /work2/e.wasm, sub/e.wasm", text.substringAfter("completely: ").substringBefore(". Starting"))
    }

    /** The IDE gives roots with `/`, while directory listings on Windows give `\`. */
    @Test
    fun `root and file may use different separators`() {
        for (root in listOf("C:/work", "C:\\work")) {
            assertEquals(
                "No component was found that exports 'x:y/f'. Skipped because it could not be read completely: broken.wasm. " +
                    "Starting without this import.",
                message(listOf("x:y/f"), listOf("C:\\work\\broken.wasm"), listOf(root)),
            )
        }
    }
}
