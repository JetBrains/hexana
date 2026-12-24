package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.providers.GenericBinaryProvider
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.providers.StructureRange
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `hexana/structure`: parse coverage and the structure ranges the hex view tints. */
class StructureInfoTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-structure")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun wireCoverage(result: JsonObject): ParseCoverage {
        val coverage = result.getValue("coverage").jsonObject
        return when (val kind = coverage.wireStr("kind")) {
            "whole" -> ParseCoverage.WholeFile
            "prefix" -> ParseCoverage.Prefix(coverage.wireLong("parsedBytes"), coverage.wireStr("missing"))
            else -> error("unknown coverage kind $kind")
        }
    }

    private fun wireRanges(result: JsonObject): List<StructureRange> = result.wireObjects("structureRanges").map {
        StructureRange(it.wireLong("offset"), it.wireLong("size"), it.wireStr("label"), it.wireOptStr("tabName"))
    }

    private fun wireTruncated(result: JsonObject): Boolean =
        result.getValue("structureRangesTruncated").jsonPrimitive.content.toBooleanStrict()

    private fun checkFixture(label: String) {
        val fixture = ParityFixtures.create(dir, label)
        val local = InProcessDocument(fixture.path)
        ParityFixtures.assertKind(label, local.provider)
        val expectedRanges = local.provider.structureRanges
        val expectedCoverage = local.provider.parseCoverage(local.fileSize)
        if (label != "unknown") assertTrue(expectedRanges.isNotEmpty(), "$label: the in-process provider has no structure ranges")
        assertTrue(expectedRanges.size < MAX_RANGES, "$label: fixture must stay under the cap")

        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val result = client.docRequest("hexana/structure", docId, 60_000).okObject()
            assertEquals(expectedCoverage, wireCoverage(result), "$label: coverage")
            assertEquals(expectedRanges, wireRanges(result), "$label: structure ranges")
            assertFalse(wireTruncated(result), "$label: nothing is cut")
        }
    }

    @Test
    fun `core Wasm structure equals the in-process provider's`() = checkFixture("core Wasm")

    @Test
    fun `component structure equals the in-process provider's`() = checkFixture("component")

    @Test
    fun `ELF structure equals the in-process provider's`() = checkFixture("ELF")

    @Test
    fun `Mach-O structure equals the in-process provider's`() = checkFixture("Mach-O")

    @Test
    fun `PE structure equals the in-process provider's`() = checkFixture("PE")

    @Test
    fun `ZIP structure equals the in-process provider's`() = checkFixture("ZIP")

    @Test
    fun `an unknown file has whole coverage and no ranges`() = checkFixture("unknown")

    @Test
    fun `a provider that parsed only a prefix reports prefix coverage`() {
        val file = Files.write(dir.resolve("prefix.bin"), ParityFixtures.pseudoRandom(1000))
        // A subclass is not "a file of no known format", so its coverage is the default prefix rule.
        val factory = ProviderFactory { _, head, _, _, _ -> object : GenericBinaryProvider(head.slice(0, 100)) {} }
        startServer(testConfig(providerFactory = factory)).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val result = client.docRequest("hexana/structure", docId, 60_000).okObject()
            val coverage = result.getValue("coverage").jsonObject
            assertEquals("prefix", coverage.wireStr("kind"))
            assertEquals(100L, coverage.wireLong("parsedBytes"))
            assertEquals("structures", coverage.wireStr("missing"))
        }
    }

    @Test
    fun `structure ranges are cut at 100000 and the flag says so`() {
        // The count comes from the file name, so one server covers just under, at and just over the cap.
        val cases = listOf(MAX_RANGES - 1 to false, MAX_RANGES to false, MAX_RANGES + 1 to true, MAX_RANGES + 50 to true)
        val factory = ProviderFactory { _, head, path, _, _ ->
            val count = Path.of(path).fileName.toString().removePrefix("ranges-").removeSuffix(".bin").toInt()
            val ranges = List(count) { StructureRange(it.toLong(), 1, "r$it") }
            object : GenericBinaryProvider(head) {
                override val structureRanges: List<StructureRange> = ranges
            }
        }
        startServer(testConfig(providerFactory = factory)).use { client ->
            for ((count, truncated) in cases) {
                val file = Files.write(dir.resolve("ranges-$count.bin"), ByteArray(16))
                val docId = client.open(file.toString()).wireStr("docId")
                val result = client.docRequest("hexana/structure", docId, 60_000).okObject()
                val ranges = wireRanges(result)
                assertEquals(minOf(count, MAX_RANGES), ranges.size, "$count ranges: how many are sent")
                assertEquals(truncated, wireTruncated(result), "$count ranges: structureRangesTruncated")
                val firstOnes = List(ranges.size) { StructureRange(it.toLong(), 1, "r$it") }
                assertEquals(firstOnes, ranges, "$count ranges: the first ones, in order")
                client.docRequest("hexana/close", docId).ok()
            }
        }
    }

    private companion object {
        const val MAX_RANGES = 100_000
    }
}
