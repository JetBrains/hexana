package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `hexana/open` returns `format.structureTab`: true exactly for core Wasm and component files, which get the
 * fixed, structure-backed Sections tab; false for every other format, whose `Sections` (if any) comes from its
 * provider's table. The flag is a provider-kind check, so open stays cheap: it builds no Wasm or component provider,
 * and at most one provider of any other kind, which the session then keeps.
 */
class StructureTabFlagTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-structure-tab")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private val expected = mapOf(
        "core Wasm" to true,
        "component" to true,
        "ELF" to false,
        "Mach-O" to false,
        "PE" to false,
        "ZIP" to false,
        "unknown" to false,
    )

    @Test
    fun `structureTab is true for core Wasm and component only`() {
        assertEquals(ParityFixtures.labels.toSet(), expected.keys)
        startServer().use { client ->
            for (label in ParityFixtures.labels) {
                val fixture = ParityFixtures.create(dir, label)
                val format = client.open(fixture.path.toString()).getValue("format").jsonObject
                val flag = assertIs<JsonPrimitive>(format["structureTab"], "$label: format.structureTab missing in $format")
                assertEquals(expected.getValue(label), flag.boolean, "$label: format.structureTab")
            }
        }
    }

    @Test
    fun `open stays cheap with the flag, at most one provider is built and slow tabs do not delay it`() {
        val factory = CountingProviderFactory()
        val tabs = InjectedTabsProvider(listOf("A", "B"))
        tabs.delays["A"] = 5_000
        tabs.delays["B"] = 5_000
        startServer(testConfig(tabProviders = listOf(tabs), providerFactory = factory)).use { client ->
            for (label in ParityFixtures.labels) {
                val fixture = ParityFixtures.create(dir, label)
                val before = factory.count.get()
                val (opened, millis) = timed { client.open(fixture.path.toString()) }
                val built = factory.count.get() - before
                if (expected.getValue(label)) {
                    assertEquals(0, built, "$label: hexana/open must not build a Wasm or component provider")
                } else {
                    assertTrue(built <= 1, "$label: hexana/open built $built providers")
                }
                assertTrue(millis < 1_000, "$label: open took $millis ms")
                val flag = opened.getValue("format").jsonObject["structureTab"]
                assertIs<JsonPrimitive>(flag, "$label: format.structureTab missing")
                assertEquals(expected.getValue(label), flag.boolean, "$label: format.structureTab")
            }
            assertEquals(0, tabs.singleTabCalls("A") + tabs.singleTabCalls("B"))
        }
    }
}
