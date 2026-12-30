package org.jetbrains.hexana.vscode.lib

import org.khronos.webgl.Int8Array
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What VS Code gets for a module whose debug info ends too early. A read behind the end of the data throws a native
 * JavaScript error here, which `catch (e: Exception)` does not catch.
 */
class SourceLocationLoadTest {

    @Test
    fun intactModuleMissesNothing() {
        val load = SourceLocationResolver.load(fixture("c-dwarf5-O0"), "app.wasm", isLldbSession = false)

        assertNotNull(load.resolver)
        assertFalse(load.sourcePositionsMissing)
        assertFalse(load.variablesMissing)
        assertNull(load.message)
        assertNull(load.logLine)
    }

    /** Line 13 is at 0x1e of the code section, see `rust-dwarf5.dwarfdump.txt`. */
    @Test
    fun rustModuleHasPositionsInItsSource() {
        val resolver = assertNotNull(SourceLocationResolver.load(fixture("rust-dwarf5"), "app.wasm", isLldbSession = false).resolver)

        val offset = resolver.sourceToAllWasmOffsets("wasm_debug.rs", 12).single()
        val shown = assertNotNull(resolver.wasmOffsetToSource(offset))

        assertEquals("wasm_debug.rs" to 13, shown.file.substringAfterLast('/') to shown.line)
    }

    @Test
    fun moduleWithoutDebugInfoMissesNothing() {
        val load = SourceLocationResolver.load(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0), "app.wasm", isLldbSession = false)

        assertNull(load.resolver)
        assertFalse(load.sourcePositionsMissing)
        assertFalse(load.variablesMissing)
        assertNull(load.message)
        assertNull(load.logLine)
    }

    @Test
    fun truncatedAbbreviationsLoseVariables() = checkVariablesMissing(".debug_abbrev")

    @Test
    fun truncatedUnitsLoseVariables() = checkVariablesMissing(".debug_info")

    private fun checkVariablesMissing(section: String) {
        val load = SourceLocationResolver.load(truncated("c-dwarf5-O0", section), "app.wasm", isLldbSession = false)

        assertTrue(load.variablesMissing)
        assertFalse(load.sourcePositionsMissing)
        assertEquals(
            "Debug info of app.wasm is incomplete. Not fully read: variables and types, inlined calls. " +
                "Breakpoints and stepping are not affected.",
            load.message,
        )
        assertFalse(load.logLine.isNullOrBlank())
        assertTrue(assertNotNull(load.resolver).knownSourceFiles().isNotEmpty())
    }

    @Test
    fun truncatedLineTableLosesPositions() {
        val load = SourceLocationResolver.load(truncated("c-dwarf5-O0", ".debug_line"), "app.wasm", isLldbSession = false)

        assertTrue(load.sourcePositionsMissing)
        assertFalse(load.variablesMissing)
        assertEquals(
            "Debug info of app.wasm is incomplete. Not fully read: source positions. Line breakpoints and steps may not work.",
            load.message,
        )
        assertFalse(load.logLine.isNullOrBlank())
        assertTrue(assertNotNull(load.resolver).hasDwarfSubprogram("add"))
    }

    @Test
    fun everythingTruncatedInAnAttachedModule() {
        val bytes = truncated(truncated(fixture("c-dwarf5-O0"), ".debug_abbrev"), ".debug_line")
        val load = SourceLocationResolver.load(bytes, null, isLldbSession = false)

        assertTrue(load.sourcePositionsMissing)
        assertTrue(load.variablesMissing)
        assertEquals(
            "Debug info of the attached module is incomplete. Not fully read: source positions, variables and types, inlined calls. " +
                "Line breakpoints and steps may not work.",
            load.message,
        )
    }

    @Test
    fun lldbSessionHasOneTextForEveryCase() {
        val rest = "Hexana could not read part of it. LLDB reads debug info on its own. If it cannot read this part either, " +
            "line breakpoints and variables may not work."
        for (section in listOf(".debug_abbrev", ".debug_line")) {
            val bytes = truncated("c-dwarf5-O0", section)
            assertEquals(
                "Debug info of app.wasm is incomplete. $rest",
                SourceLocationResolver.load(bytes, "app.wasm", isLldbSession = true).message,
            )
            assertEquals(
                "Debug info of the attached module is incomplete. $rest",
                SourceLocationResolver.load(bytes, null, isLldbSession = true).message,
            )
        }
        assertNull(SourceLocationResolver.load(fixture("c-dwarf5-O0"), "app.wasm", isLldbSession = true).message)
    }

    private fun truncated(name: String, section: String): ByteArray = truncated(fixture(name), section)

    /** The module with only the first half of the custom [section]. */
    private fun truncated(module: ByteArray, section: String): ByteArray {
        val result = module.take(8).toMutableList()
        var position = 8
        var isFound = false
        while (position < module.size) {
            val id = module[position].toInt()
            val (size, content) = uleb(module, position + 1)
            val end = content + size
            var kept = module.slice(content until end)
            if (id == 0) {
                val (nameSize, nameStart) = uleb(module, content)
                val dataStart = nameStart + nameSize
                if (module.decodeToString(nameStart, dataStart) == section) {
                    kept = module.slice(content until dataStart + (end - dataStart) / 2)
                    isFound = true
                }
            }
            result += id.toByte()
            result += uleb(kept.size)
            result += kept
            position = end
        }
        assertTrue(isFound, "no section $section")
        return result.toByteArray()
    }

    /** The number at [start] and the position behind it. */
    private fun uleb(bytes: ByteArray, start: Int): Pair<Int, Int> {
        var position = start
        var value = 0
        var shift = 0
        do {
            val byte = bytes[position++].toInt()
            value = value or ((byte and 0x7f) shl shift)
            shift += 7
        } while (byte and 0x80 != 0)
        return value to position
    }

    private fun uleb(value: Int): List<Byte> {
        val bytes = mutableListOf<Byte>()
        var rest = value
        while (rest >= 0x80) {
            bytes += ((rest and 0x7f) or 0x80).toByte()
            rest = rest shr 7
        }
        return bytes + rest.toByte()
    }

    /** A module of `debugInfo/dwarf-fixtures`. The tests run in a folder below the root of the repository. */
    private fun fixture(name: String): ByteArray {
        val fs = nodeRequire("fs")
        val path = nodeRequire("path")
        var folder = nodeRequire("process").cwd().unsafeCast<String>()
        while (true) {
            val file = path.join(folder, "debugInfo/dwarf-fixtures/test-data/wasm32", "$name.wasm").unsafeCast<String>()
            if (fs.existsSync(file).unsafeCast<Boolean>()) {
                return Int8Array(fs.readFileSync(file).unsafeCast<Int8Array>()).unsafeCast<ByteArray>()
            }
            val parent = path.dirname(folder).unsafeCast<String>()
            check(parent != folder) { "$name.wasm is not found" }
            folder = parent
        }
    }

    private fun nodeRequire(module: String): dynamic = js("eval('require')(module)")
}
