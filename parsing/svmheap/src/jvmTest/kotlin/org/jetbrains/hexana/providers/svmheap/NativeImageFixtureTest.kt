package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseSuccess
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Ce21FixtureTest : NativeImageFixtureTest("ce-21", Totals(97352, 913, 48032, typesHash = 1532194309)) {
    @Test
    fun `uses eight byte references`() {
        val layout = heap().layout
        assertEquals(listOf(8, 3, 8, 0), with(layout) { listOf(headerBytes, reservedHeaderBits, referenceBytes, referenceShift) })
    }
}

class Ce25FixtureTest : NativeImageFixtureTest("ce-25", Totals(88411, 963, 507640, typesHash = 1209895259))

data class Totals(val objectCount: Long, val typeCount: Int, val unattributedBytes: Long, val typesHash: Int)

/**
 * Images written by real GraalVM builds, see `test-data/README.md`. A missing fixture is a failure, not a skip: synthetic heaps
 * alone do not prove that the reader understands real images.
 */
abstract class NativeImageFixtureTest(private val fixture: String, private val totals: Totals) {
    /** The hash covers every type name, count and size, see `test-data/README.md`. */
    @Test
    fun `reads the same totals as before`() {
        val heap = heap()
        assertEquals(totals, Totals(heap.objectCount, heap.types.size, heap.unattributedBytes, heap.types.hashCode()))
    }

    @Test
    fun `counts fixture marker objects`() {
        val types = heap().types.associateBy { it.typeName }
        assertEquals(37, assertNotNull(types["HeapMarker"], "HeapMarker is missing").count)
        // The API has no per-object data, so this is a lower bound. The histogram test checks exact totals.
        assertTrue(assertNotNull(types["[I"], "int[] is missing").shallowBytes >= 12345 * 4)
    }

    @Test
    fun `matches build histogram`() {
        val expected = parseTotalHistogram(fixtureFile("histogram.txt").readText())
        assertTrue(expected.size > 100, "Only ${expected.size} histogram rows were recognized")
        val heap = heap()
        val actual = heap.types.groupBy { histogramName(it.typeName) }.mapValues { (name, same) ->
            SvmTypeStatistics(name, same.sumOf { it.count }, same.sumOf { it.shallowBytes })
        }

        for (name in listOf("HeapMarker", "java.lang.String", "byte[]", "java.lang.Class")) {
            assertEquals(assertNotNull(expected[name], "$name is not in the histogram"), actual[name])
        }
        assertWithinHalfPercent("object count", expected.values.sumOf { it.count }, heap.objectCount)
        assertWithinHalfPercent("shallow bytes", expected.values.sumOf { it.shallowBytes }, heap.types.sumOf { it.shallowBytes })

        val different = expected.filter { (name, statistics) -> actual[name] != statistics }
        assertTrue(
            different.size * 100 <= expected.size * 5,
            "${different.size} of ${expected.size} types differ:\n" +
                different.entries.take(30).joinToString("\n") { (name, statistics) -> "$statistics, read ${actual[name]}" },
        )
    }

    /** Pins the measured layout, recorded in `<fixture>.layout.txt` as one `name=value` line per property. */
    @Test
    fun `reports expected layout`() {
        assertEquals(fixtureFile("layout.txt").readText().trim(), heap().layout.describe())
    }

    protected fun heap(): SvmImageHeap {
        val result = SvmImageHeapReader.read(fixtureImage(fixture).toCommonByteBuffer())
        return assertIs<NativeParseSuccess<SvmImageHeap>>(result, "${result.diagnostics}").value
    }

    private fun fixtureFile(extension: String): File = fixtureFile(fixture, extension)

    private fun assertWithinHalfPercent(what: String, expected: Long, actual: Long) =
        assertTrue(abs(expected - actual) * 200 <= expected, "$what: expected $expected within 0.5%, got $actual")
}

internal fun fixtureImage(fixture: String): ByteArray =
    GZIPInputStream(fixtureFile(fixture, "elf.gz").inputStream()).use { it.readBytes() }

private fun fixtureFile(fixture: String, extension: String): File {
    val file = File("test-data/$fixture.$extension")
    assertTrue(file.isFile, "Missing fixture $file, see test-data/README.md")
    return file
}

class NativeImageReaderTest {
    @Test
    fun `reports missing section`() {
        val bytes = File("../native-fixtures/test-data/elf/sample.elf").readBytes()
        val result = assertIs<NativeParseFailure>(SvmImageHeapReader.read(bytes.toCommonByteBuffer()))
        assertEquals("svmheap.section_not_found", result.diagnostics.single().code)
    }

    /** Prints what the reader finds in the binary named by `HEXANA_NATIVE_IMAGE`. */
    @Test
    fun `reads image from environment`() {
        val path = System.getenv("HEXANA_NATIVE_IMAGE")
        assumeTrue("HEXANA_NATIVE_IMAGE is not set", !path.isNullOrBlank())
        val result = SvmImageHeapReader.read(File(path).readBytes().toCommonByteBuffer())
        val heap = assertIs<NativeParseSuccess<SvmImageHeap>>(result, "${result.diagnostics}").value
        println("section ${heap.sectionRange}")
        println(heap.layout.describe())
        println("objects=${heap.objectCount} types=${heap.types.size} unattributedBytes=${heap.unattributedBytes}")
        heap.types.take(30).forEach { println("${it.count}\t${it.shallowBytes}\t${it.typeName}") }
        // Everything the reader reports, so that a full image and its slimmed copy can be compared by one number.
        println("typesHash=${heap.types.hashCode()}")
    }
}

private fun SvmHeapLayout.describe(): String = """
    headerBytes=$headerBytes
    reservedHeaderBits=$reservedHeaderBits
    referenceBytes=$referenceBytes
    referenceShift=$referenceShift
    heapBaseGap=$heapBaseGap
    classHubOffset=$classHubOffset
    hubNameOffset=$hubNameOffset
    hubLayoutEncodingOffset=$hubLayoutEncodingOffset
    arrayLengthOffset=$arrayLengthOffset
""".trimIndent()
