package org.jetbrains.hexana.run

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.shared.WasmDebugInfoPart
import java.io.File

/** The text of a variable in a Wasmtime or WAMR session for which LLDB has no value. */
class WasmStackFrameTextTest : BasePlatformTestCase() {

    private lateinit var lldb: ScriptedLldb

    override fun setUp() {
        super.setUp()
        lldb = ScriptedLldb()
    }

    override fun tearDown() {
        try {
            lldb.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** `sum` has a location list in `.debug_loclists`, which Hexana does not read. The debug info counts as complete. */
    fun testUnreadLocation() = assertEquals(NOT_READ, textOf("sum", "add", "c-dwarf5-O2"))

    /** The unit of `add_twice` was not read, so Hexana does not know its variables. */
    fun testUnknownVariableInIncompleteDebugInfo() =
        assertEquals(NOT_READ, textOf("first", "add_twice", "broken/one-unit-unsupported", setOf(WasmDebugInfoPart.VARIABLES)))

    fun testUnknownVariableInCompleteDebugInfo() = assertEquals("<DWARF metadata missing>", textOf("first", "add", "c-dwarf5-O0"))

    /** An unread line table says nothing about variables. */
    fun testUnknownVariableWithUnreadLineTable() = assertEquals(
        "<DWARF metadata missing>",
        textOf("first", "add", "broken/line-table", setOf(WasmDebugInfoPart.SOURCE_POSITIONS)),
    )

    /** TinyGo writes no location for the parameters of `add`. */
    fun testNoLocationFromTheCompiler() {
        val module = File("../wasmParser/src/commonTest/resources/go/main.wasm").readBytes()
        assertEquals("<no location, value may have been optimized out>", textOf("x", "add", module, emptySet()))
    }

    private fun textOf(variable: String, function: String, fixture: String, missing: Set<WasmDebugInfoPart> = emptySet()): String =
        textOf(variable, function, WasmDebugFixtures.bytes(fixture), missing)

    private fun textOf(variable: String, function: String, module: ByteArray, missing: Set<WasmDebugInfoPart>): String {
        lldb.onCommand = { command ->
            when {
                command == "frame variable" -> lldb.stdout("(int) $variable = <variable not available>")
                "FindVariable('$variable')" in command -> lldb.stdout("valid=False loc=None")
            }
        }
        val frame = WasmStackFrame(
            sourcePosition = null,
            functionName = function,
            lldb = lldb.communicator,
            dwarfVariableResolver = checkNotNull(WasmDwarfVariableResolver.create(module)),
            guestOnly = true,
            missing = missing,
        )
        val list = frame.variables()
        assertEquals(1, list.size())
        assertEquals(variable, list.getName(0))
        return (list.getValue(0) as WasmLocalVariable).presentationValue
    }

    private companion object {
        const val NOT_READ = "<location not read, value unknown>"
    }
}
