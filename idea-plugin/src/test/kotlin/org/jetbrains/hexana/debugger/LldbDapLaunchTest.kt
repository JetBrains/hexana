package org.jetbrains.hexana.debugger

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.jetbrains.hexana.debugger.local.LldbDapLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class LldbDapLaunchTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** The paths and the executable flag are those of macOS and Linux. */
    @Before
    fun notOnWindows() = assumeFalse("Not offered on Windows", SystemInfo.isWindows)

    private fun arguments(line: GeneralCommandLine, functions: List<String> = emptyList(), isLinux: Boolean = false) =
        LldbDapLaunch.arguments(LocalProgram(line, functions), emptyList(), isLinux)

    @Test
    fun arguments() {
        val inherited = System.getenv().keys.first { it != "PROBE" && it != "PATH" }
        val line = GeneralCommandLine("/bin/demo", "one", "two words", "")
            .withWorkingDirectory(Path.of("/work"))
            .withEnvironment(mapOf("PROBE" to "a=b c", inherited to "own"))
        val map = listOf(listOf("/real", "/link"))
        val result = LldbDapLaunch.arguments(LocalProgram(line), map, isLinux = false)

        assertEquals("/bin/demo", result["program"])
        assertEquals(listOf("one", "two words", ""), result["args"])
        assertEquals("/work", result["cwd"])
        assertEquals(listOf("settings set target.source-map \"/real\" \"/link\""), result["preRunCommands"])
        assertTrue("lldb-dap would not escape the paths", "sourceMap" !in result)
        @Suppress("UNCHECKED_CAST")
        val environment = result["env"] as List<String>
        assertTrue("$environment", "PROBE=a=b c" in environment)
        assertEquals("own variables win", listOf("$inherited=own"), environment.filter { it.startsWith("$inherited=") })
        assertTrue("inherited variables are there", environment.any { it.startsWith("PATH=") })
    }

    @Test
    fun workingDirectoryDefault() {
        assertEquals("/some/folder", arguments(GeneralCommandLine("/some/folder/demo"))["cwd"])
    }

    @Test
    fun noOptionalKeys() {
        assertEquals(setOf("program", "args", "cwd", "env"), arguments(GeneralCommandLine("/bin/demo")).keys)
    }

    @Test
    fun externalSymbolLookup() {
        val line = GeneralCommandLine("/bin/demo")
        assertEquals(
            listOf("settings set symbols.enable-external-lookup false"),
            arguments(line, isLinux = true)["initCommands"],
        )
        assertTrue("initCommands" !in arguments(line, isLinux = false))
    }

    @Test
    fun stopAtFunctions() {
        assertEquals(
            listOf("breakpoint set --name trap_b --name trap_a"),
            arguments(GeneralCommandLine("/bin/demo"), listOf("trap_b", "trap_a"))["preRunCommands"],
        )
    }

    private fun beforeRun(sourceMap: List<List<String>>, vararg functions: String): Any? =
        LldbDapLaunch.arguments(LocalProgram(GeneralCommandLine("/bin/demo"), functions.toList()), sourceMap, false)["preRunCommands"]

    /** The expected text is what LLDB reads back as the original paths. */
    @Test
    fun sourceMapPathsAreEscaped() {
        val map = listOf(
            listOf("""/a "q" b""", """/back\slash\"""),
            listOf("""/tick`1`""", """/mix\`\"x"""),
            listOf("/plain \$HOME 'x'", "/own"),
        )
        assertEquals(
            listOf(
                """settings set target.source-map "/a \"q\" b" "/back\\slash\\" "/tick\`1\`" "/mix\\\`\\\"x" """ +
                    """"/plain ${'$'}HOME 'x'" "/own"""",
                "breakpoint set --name trap",
            ),
            beforeRun(map, "trap"),
        )
    }

    @Test
    fun sourceMapLeavesOutPathsWithControlCharacters() {
        val good = listOf("/real", "/link")
        val bad = listOf(listOf("/a\nb", "/link1"), listOf("/real2", "/c\rd"), listOf("/e\u0000", "/link3"))
        assertEquals(listOf("settings set target.source-map \"/real\" \"/link\""), beforeRun(listOf(bad[0], good, bad[1], bad[2])))
        assertEquals(null, beforeRun(bad))
    }

    // Source map. The links of the computer are the map `links`: a path below a key is really below its value.

    private fun sourceMap(roots: List<String>, files: List<String>, vararg links: Pair<String, String>): List<List<String>> =
        LldbDapLaunch.sourceMap(roots, files) { path ->
            links.firstOrNull { (link, _) -> path == link || path.startsWith("$link/") }
                ?.let { (link, real) -> real + path.removePrefix(link) } ?: path
        }

    @Test
    fun sourceMapWithoutLinksIsEmpty() {
        assertEquals(emptyList<Any>(), sourceMap(listOf("/project"), listOf("/project/a.blood", "/other/b.blood")))
    }

    @Test
    fun sourceMapOfLinkedRoot() {
        assertEquals(listOf(listOf("/real", "/link")), sourceMap(listOf("/link"), emptyList(), "/link" to "/real"))
    }

    @Test
    fun sourceMapOfBreakpointOutsideTheRoots() {
        assertEquals(
            listOf(listOf("/real/lib", "/own/linked")),
            sourceMap(listOf("/project"), listOf("/own/linked/src/deep/a.blood"), "/own/linked" to "/real/lib"),
        )
    }

    @Test
    fun sourceMapSkipsFileLinkWithAnotherName() {
        assertEquals(emptyList<Any>(), sourceMap(emptyList(), listOf("/own/a.blood"), "/own/a.blood" to "/real/b.blood"))
    }

    @Test
    fun sourceMapSkipsPathsThatDoNotExist() {
        assertEquals(emptyList<Any>(), LldbDapLaunch.sourceMap(listOf("/gone"), listOf("/gone/a.blood")) { null })
    }

    @Test
    fun sourceMapHasNoDuplicates() {
        assertEquals(
            listOf(listOf("/real", "/link")),
            sourceMap(listOf("/link", "/link"), listOf("/link/a.blood", "/link/b.blood"), "/link" to "/real"),
        )
    }

    @Test
    fun sourceMapKeepsTheFirstPairOfTheSameRealFolder() {
        assertEquals(
            listOf(listOf("/real", "/link1")),
            sourceMap(listOf("/link1", "/link2"), emptyList(), "/link1" to "/real", "/link2" to "/real"),
        )
    }

    @Test
    fun sourceMapStartsWithTheLongestRealPath() {
        assertEquals(
            listOf(listOf("/real/inner/more", "/b"), listOf("/real/inner", "/c"), listOf("/real", "/a")),
            sourceMap(listOf("/a", "/b", "/c"), emptyList(), "/a" to "/real", "/b" to "/real/inner/more", "/c" to "/real/inner"),
        )
    }

    // Program check

    private fun program(name: String = "demo", executable: Boolean = true): Path {
        val file = Files.writeString(temp.root.toPath().resolve(name), "")
        file.toFile().setExecutable(executable)
        return file
    }

    private fun refused(line: GeneralCommandLine): String? =
        assertThrows(ExecutionException::class.java) { LldbDapLaunch.checkProgram(line) }.message

    @Test
    fun programCheckAcceptsAnExecutableFile() {
        LldbDapLaunch.checkProgram(GeneralCommandLine(program().toString()))
        LldbDapLaunch.checkProgram(GeneralCommandLine(program().toString()).withWorkingDirectory(temp.root.toPath()))
    }

    @Test
    fun programCheckRefusesRelativePath() {
        // `sh` exists on PATH, and `gradlew`-like names may exist in the current folder. Neither may count.
        assertEquals("The program to debug does not exist: sh", refused(GeneralCommandLine("sh")))
    }

    @Test
    fun programCheckRefusesMissingFile() {
        val missing = temp.root.resolve("missing").path
        assertEquals("The program to debug does not exist: $missing", refused(GeneralCommandLine(missing)))
    }

    @Test
    fun programCheckRefusesFolder() {
        val folder = temp.newFolder("folder").path
        assertEquals("The program to debug is not an executable file: $folder", refused(GeneralCommandLine(folder)))
    }

    @Test
    fun programCheckRefusesFileThatIsNotExecutable() {
        val file = program("text", executable = false)
        assertEquals("The program to debug is not an executable file: $file", refused(GeneralCommandLine(file.toString())))
    }

    @Test
    fun programCheckRefusesMissingWorkingDirectory() {
        val line = GeneralCommandLine(program().toString())
        val missing = temp.root.toPath().resolve("missing")
        val file = program("file")
        assertEquals("The working directory does not exist: $missing", refused(line.withWorkingDirectory(missing)))
        assertEquals("The working directory does not exist: $file", refused(line.withWorkingDirectory(file)))
    }
}
