package org.jetbrains.hexana.run

import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.shared.SourceFileMatch
import org.jetbrains.hexana.shared.WasmLineLookup.Found
import org.jetbrains.hexana.shared.WasmLineLookup.NotFound
import org.jetbrains.hexana.shared.WasmLineLookup.Reason
import org.jetbrains.hexana.shared.WasmSourceLines
import java.nio.file.Files

/** The search of a session, with real files next to the module. */
class WasmSourceLineSearchTest : BasePlatformTestCase() {

    /** The module names several files `lib.rs`. Links make all of these paths one file. */
    fun testFileWithSeveralPathsInTheModule_isFound() {
        val module = WasmDebugFixtures.bytes("dwarf-memvars")
        val paths = sortedSetOf<String>()
        WasmSourceLines.create(module.toCommonByteBuffer()).find(1) { paths += it; SourceFileMatch.DIFFERENT }
        val otherPaths = paths.filter { it.endsWith("/lib.rs") && !it.startsWith("/") }
        assertTrue("$paths", "lib.rs" in paths && otherPaths.isNotEmpty())

        val folder = FileUtil.createTempDirectory("lines", null).toPath().toRealPath()
        val source = Files.writeString(folder.resolve("lib.rs"), "")
        for (path in otherPaths) {
            val link = folder.resolve(path)
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, source)
        }
        val search = WasmSourceLineSearch(
            project,
            modulePath = folder.resolve("app.wasm").toString(),
            module = { module.toCommonByteBuffer() },
            isSessionStopped = { false },
            onUse = {},
        )

        assertEquals(Found(listOf(0x130)), search.find(source.toString(), 10))
        assertEquals(NotFound(Reason.NO_CODE_ON_LINE), search.find(source.toString(), 100_000))
    }
}
