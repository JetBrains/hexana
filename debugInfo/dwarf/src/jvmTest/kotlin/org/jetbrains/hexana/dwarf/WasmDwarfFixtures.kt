package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/** The modules of `debugInfo/dwarf-fixtures/test-data/wasm32` and the facts written down for them, see the README there. */
internal object WasmDwarfFixtures {
    val fixturesDir: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve("debugInfo").resolve("dwarf-fixtures") }
        .first { Files.isDirectory(it) }
    val wasmDir: Path = fixturesDir.resolve("test-data").resolve("wasm32")

    fun bytes(module: String): ByteArray = Files.readAllBytes(wasmDir.resolve("$module.wasm"))

    /** The rows of `expected.tsv` for [fixture]. */
    fun expected(fixture: String): List<ExpectedFact> = expected().filter { it.fixture == fixture }

    fun expected(): List<ExpectedFact> = tsvRows("expected.tsv").map { (fixture, kind, function, name, value) ->
        ExpectedFact(fixture, kind, function, name, value)
    }

    fun runValues(): List<RunValue> = tsvRows("run-values.tsv").map {
        RunValue(it[0], it[1], it[2].toInt(), it[3].removePrefix("0x").toInt(16), it[4], it[5])
    }

    private fun tsvRows(file: String): List<List<String>> = Files.readAllLines(wasmDir.resolve(file))
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.split('\t') }
}

/** One row of `expected.tsv`. */
internal data class ExpectedFact(val fixture: String, val kind: String, val function: String, val name: String, val value: String)

/** One row of `run-values.tsv`; [offset] is relative to the code section. */
internal data class RunValue(
    val fixture: String,
    val function: String,
    val line: Int,
    val offset: Int,
    val variable: String,
    val value: String,
)

/** A wasm module opened for the DWARF readers without a dependency on `wasmParser`. */
internal class WasmDwarfModule(bytes: ByteArray) {
    val buffer: CommonByteBuffer = bytes.toCommonByteBuffer()
    val accessor: DwarfAccessor = CustomSectionAccessor(debugSections(bytes))

    fun subprograms(): List<DwarfSubprogramInfo> = with(DwarfVariableInfoExtractor(accessor)) { buffer.extractSubprograms() }

    fun globals(): List<DwarfVariableInfo> = with(DwarfVariableInfoExtractor(accessor)) { buffer.extractGlobalVariables() }

    /** Every DIE of every unit, parents first. */
    fun dies(): List<DebugInformationEntry> {
        val units = with(accessor.debugInfoSection()!!) { buffer.scanDwarfInfo() }
        return units.flatMap { unit -> unit.children.flatMap { it.withDescendants() } }
    }
}

private fun DebugInformationEntry.withDescendants(): List<DebugInformationEntry> =
    listOf(this) + children.flatMap { it.withDescendants() }

private class DebugSection(val name: String, val contentOffset: Int, val contentSize: Int)

private class CustomSectionAccessor(private val sections: List<DebugSection>) : DwarfAccessor {
    override fun section(name: String): DwarfSection? {
        val found = sections.find { it.name == name } ?: return null
        val offset = found.contentOffset
        val size = found.contentSize
        return when (name) {
            ".debug_line" -> DwarfLineSection(offset, size, this)
            ".debug_info" -> DwarfInfoSection(offset, size, this)
            ".debug_abbrev" -> DwarfAbbrevSection(offset, size, this)
            ".debug_str" -> DwarfStrSection(offset, size, this)
            ".debug_line_str" -> DwarfLineStrSection(offset, size, this)
            ".debug_addr" -> DwarfAddressSection(offset, size, this)
            ".debug_loc" -> DwarfLocSection(offset, size, this)
            ".debug_str_offsets" -> DwarfStrOffsetsSection(offset, size, this)
            else -> DwarfSection(offset, size, this)
        }
    }

    override fun debugLineSection() = section(".debug_line") as? DwarfLineSection
    override fun debugInfoSection() = section(".debug_info") as? DwarfInfoSection
    override fun debugAbbrevSection() = section(".debug_abbrev") as? DwarfAbbrevSection
    override fun debugStrSection() = section(".debug_str") as? DwarfStrSection
    override fun debugAddrSection() = section(".debug_addr") as? DwarfAddressSection
    override fun debugLocSection() = section(".debug_loc") as? DwarfLocSection
}

private fun debugSections(bytes: ByteArray): List<DebugSection> {
    var position = 8 // magic and version

    fun uleb(): Int {
        var value = 0
        var shift = 0
        while (true) {
            val byte = bytes[position++].toInt()
            value = value or ((byte and 0x7f) shl shift)
            if (byte and 0x80 == 0) return value
            shift += 7
        }
    }

    val sections = mutableListOf<DebugSection>()
    while (position < bytes.size) {
        val id = bytes[position++].toInt()
        val size = uleb()
        val end = position + size
        if (id == 0) {
            val nameLength = uleb()
            val name = bytes.decodeToString(position, position + nameLength)
            position += nameLength
            if (name.startsWith(".debug_")) sections += DebugSection(name, position, end - position)
        }
        position = end
    }
    return sections
}

/** A frame base or a location as `expected.tsv` writes it, for example `fbreg+12`, `local0` or `0x400`; `unread` without one. */
internal fun DwarfLocationDescription?.asFact(): String = when (val operation = this?.operations?.firstOrNull()) {
    null -> "unread"
    is DwarfExprOp.FrameBaseOffset -> "fbreg+${operation.offset}"
    is DwarfExprOp.WasmLocal -> "local${operation.index}"
    is DwarfExprOp.WasmGlobalU32 -> "global${operation.index}"
    is DwarfExprOp.Address -> "0x${operation.address.toString(16)}"
    else -> operation.toString()
}
