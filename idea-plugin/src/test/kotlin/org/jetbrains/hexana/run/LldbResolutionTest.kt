package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import java.nio.file.Files
import java.nio.file.Path

class LldbResolutionTest : UsefulTestCase() {

    fun testTheFirstSetSourceWinsInEveryCombination() {
        val choices = listOf(true, false)
        for (configuration in choices) for (settings in choices) for (sdk in choices) for (default in choices) {
            var lookups = 0
            val resolved = resolveLldb(
                configurationPath = "/run/lldb".takeIf { configuration },
                settingsPath = "/settings/lldb".takeIf { settings },
                wasiSdk = WasiSdkLldb(33, "/sdk/lldb").takeIf { sdk },
                findDefault = {
                    lookups++
                    "/default/lldb".takeIf { default }
                },
            )

            val expected = when {
                configuration -> ResolvedLldb("/run/lldb", LldbSource.RUN_CONFIGURATION)
                settings -> ResolvedLldb("/settings/lldb", LldbSource.SETTINGS)
                sdk -> ResolvedLldb("/sdk/lldb", LldbSource.WASI_SDK, 33)
                default -> ResolvedLldb("/default/lldb", LldbSource.DEFAULT)
                else -> ResolvedLldb(WasmDebugRunner.DEFAULT_LLDB_PATH, LldbSource.NOT_FOUND)
            }
            val case = "configuration=$configuration settings=$settings sdk=$sdk default=$default"
            assertEquals(case, expected, resolved)
            assertEquals("lookups of the default, $case", if (configuration || settings || sdk) 0 else 1, lookups)
        }
    }

    fun testBlankPathsDoNotCountAndSpacesAroundAPathAreDropped() {
        for (blank in listOf("", "  ", "\t")) {
            assertEquals(
                ResolvedLldb("/sdk/lldb", LldbSource.WASI_SDK, 33),
                resolveLldb(blank, blank, WasiSdkLldb(33, "/sdk/lldb")) { "/default/lldb" },
            )
        }
        assertEquals(ResolvedLldb("/a b/lldb", LldbSource.RUN_CONFIGURATION), resolveLldb(" /a b/lldb ", null, null) { null })
        assertEquals(ResolvedLldb("/a b/lldb", LldbSource.SETTINGS), resolveLldb(" ", " /a b/lldb ", null) { null })
    }

    fun testSameLldbIsTrueOnlyForTheSameFile() {
        withTemporaryDirectory { directory ->
            val lldb = Files.createFile(directory.resolve("lldb")).toString()
            val other = Files.createFile(directory.resolve("other")).toString()
            Files.createDirectory(directory.resolve("a"))

            assertTrue("equal", isSameLldb(lldb, lldb))
            assertTrue("a/..", isSameLldb(lldb, "$directory/a/../lldb"))
            assertTrue("spaces", isSameLldb(" $lldb ", lldb))
            assertFalse("different files", isSameLldb(lldb, other))
        }
    }

    fun testSameLldbFollowsSymbolicLinks() {
        withTemporaryDirectory { directory ->
            val lldb = Files.createFile(directory.resolve("lldb"))
            val link = try {
                Files.createSymbolicLink(directory.resolve("link"), lldb)
            } catch (_: Exception) {
                return@withTemporaryDirectory // Windows without the right to create links
            }

            assertTrue(isSameLldb(link.toString(), lldb.toString()))
        }
    }

    fun testSameLldbNeverThrows() {
        val missing = "/no/such/folder/lldb"
        assertTrue("equal paths of a missing file", isSameLldb(missing, "/no/such/other/../folder/lldb"))
        assertFalse("two missing files", isSameLldb(missing, "/no/such/folder/other"))
        assertFalse("invalid path", isSameLldb("bad\u0000path", missing))
        assertFalse("invalid path", isSameLldb(missing, "bad\u0000path"))
    }

    private fun withTemporaryDirectory(test: (Path) -> Unit) {
        val directory = Files.createTempDirectory("hexana-same-lldb")
        try {
            test(directory)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
