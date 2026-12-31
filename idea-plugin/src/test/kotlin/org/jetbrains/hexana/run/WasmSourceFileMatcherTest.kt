package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.shared.SourceFileMatch
import org.jetbrains.hexana.shared.SourceFileMatch.DIFFERENT
import org.jetbrains.hexana.shared.SourceFileMatch.SAME
import org.jetbrains.hexana.shared.SourceFileMatch.UNCERTAIN

/**
 * Is a path in the module's line table the file of the breakpoint? A session gets the breakpoints of the whole project, so
 * an equal file name proves nothing.
 */
class WasmSourceFileMatcherTest : UsefulTestCase() {

    /** The files that exist here. */
    private var files = setOf<String>()

    // ---- The path is absolute ----

    fun testAbsolutePath_ofTheBreakpointsFile() {
        files = setOf("/project/src/lib.rs", "/project/main.wat")
        for (path in files) assertMatch(SAME, breakpoint = path, dwarf = path)
        assertMatch(SAME, "/project/src/lib.rs", "/project/target/../src/./lib.rs")
    }

    fun testAbsolutePath_ofAnotherFileWithTheSameName() {
        files = setOf("/project/a/main.wat", "/project/b/main.wat", "/project/a/src/lib.rs", "/project/b/src/lib.rs")
        assertMatch(DIFFERENT, "/project/a/main.wat", "/project/b/main.wat")
        assertMatch(DIFFERENT, "/project/a/src/lib.rs", "/project/b/src/lib.rs")
    }

    /** The other file exists, so equal folder names do not count. */
    fun testAbsolutePath_ofAnExistingCopy() {
        files = setOf("/project/crate/src/lib.rs", "/backup/project/crate/src/lib.rs")
        assertMatch(DIFFERENT, "/project/crate/src/lib.rs", "/backup/project/crate/src/lib.rs")
    }

    fun testModuleBuiltOnAnotherMachine() {
        files = setOf("/project/crate/src/lib.rs", "/project/parser/lexer.c", "/project/main.wat")
        assertMatch("3 equal components", SAME, "/project/crate/src/lib.rs", "/build/agent/crate/src/lib.rs")
        assertMatch("Windows", SAME, "/project/crate/src/lib.rs", "C:\\agent\\crate\\src\\lib.rs")
        assertMatch("a folder that is not generic", SAME, "/project/parser/lexer.c", "/build/parser/lexer.c")
        assertMatch("src is in every crate", UNCERTAIN, "/project/crate/src/lib.rs", "/build/other/src/lib.rs")
        assertMatch("only the name", UNCERTAIN, "/project/main.wat", "/build/main.wat")
    }

    // ---- The path is relative ----

    fun testRelativePath_isFoundFromTheFolderOfTheModule() {
        files = setOf("/project/crate/src/lib.rs", "/project/crate/main.wat")
        val module = "/project/crate/target/wasm32-wasip1/debug/app.wasm"
        assertMatch(SAME, "/project/crate/src/lib.rs", "src/lib.rs", module)
        assertMatch(SAME, "/project/crate/main.wat", "main.wat", module)
        assertMatch(SAME, "/project/crate/main.wat", "./main.wat", module)
    }

    /** The nearest file is the one that was compiled. */
    fun testRelativePath_ofAnotherFileWithTheSameName() {
        files = setOf("/project/a/src/lib.rs", "/project/b/src/lib.rs", "/project/a/main.wat", "/project/b/main.wat", "/project/main.wat")
        for (path in listOf("src/lib.rs", "main.wat")) {
            assertMatch(SAME, "/project/b/$path", path, "/project/b/out/app.wasm")
            assertMatch(DIFFERENT, "/project/a/$path", path, "/project/b/out/app.wasm")
        }
        assertMatch(DIFFERENT, "/project/main.wat", "main.wat", "/project/b/out/app.wasm")
    }

    fun testRelativePath_ofAModuleOutsideTheProject() {
        files = setOf("/project/src/lib.rs", "/builds/app/src/lib.rs", "/builds/far/main.wat", "/project/main.wat")
        assertMatch("two folders up", DIFFERENT, "/project/src/lib.rs", "src/lib.rs", "/builds/app/out/debug/app.wasm")
        assertMatch("then the project folder", SAME, "/project/main.wat", "main.wat", "/builds/far/x/y/z/app.wasm")
    }

    fun testRelativePath_withoutAnyFileThere() {
        files = setOf("/project/deep/crate/src/lib.rs", "/project/web/main.wat", "/project/c/parser/lexer.c")
        val module = "/project/out/app.wasm"
        assertMatch("3 equal components", SAME, "/project/deep/crate/src/lib.rs", "crate/src/lib.rs", "/elsewhere/x/app.wasm")
        assertMatch("a folder that is not generic", SAME, "/project/c/parser/lexer.c", "parser/lexer.c", module)
        assertMatch("src/lib.rs is in every crate", UNCERTAIN, "/project/crate/src/lib.rs", "src/lib.rs", module)
        assertMatch("only the name", UNCERTAIN, "/project/web/main.wat", "main.wat", module)
        assertMatch("not the whole path", UNCERTAIN, "/project/c/parser/lexer.c", "vendor/parser/lexer.c", module)
    }

    // ---- Always ----

    fun testOtherFileName_isDifferent() {
        files = setOf("/project/crate/src/lib.rs")
        for (path in listOf("/project/crate/src/main.rs", "crate/src/main.rs", "main.rs", "/build/x/crate/src/mylib.rs", "")) {
            assertMatch(DIFFERENT, "/project/crate/src/lib.rs", path)
        }
    }

    fun testWithoutAProjectFolder() {
        files = setOf("/tmp/app/main.wat")
        assertEquals(SAME, matcher("/tmp/app/main.wasm", projectFolder = null).match("/tmp/app/main.wat", "main.wat"))
    }

    /** `/var` is a link to `/private/var` on macOS. The function for existing files returns the canonical path. */
    fun testLinkToTheFile_isTheFile() {
        val matcher = WasmSourceFileMatcher("/var/app/main.wasm", "/var/app") { path ->
            path.removePrefix("/private").takeIf { it == "/var/app/main.wat" }?.let { "/private$it" }
        }
        assertEquals(SAME, matcher.match("/var/app/main.wat", "/private/var/app/main.wat"))
        assertEquals(SAME, matcher.match("/private/var/app/main.wat", "main.wat"))
    }

    private fun matcher(modulePath: String, projectFolder: String? = "/project") =
        WasmSourceFileMatcher(modulePath, projectFolder) { path -> path.takeIf { it in files } }

    private fun assertMatch(expected: SourceFileMatch, breakpoint: String, dwarf: String, modulePath: String = "/project/out/app.wasm") =
        assertMatch("", expected, breakpoint, dwarf, modulePath)

    private fun assertMatch(
        why: String,
        expected: SourceFileMatch,
        breakpoint: String,
        dwarf: String,
        modulePath: String = "/project/out/app.wasm",
    ) = assertEquals("$why: $dwarf for $breakpoint", expected, matcher(modulePath).match(breakpoint, dwarf))
}
