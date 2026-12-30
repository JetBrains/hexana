package org.jetbrains.hexana.dwarf

/**
 * The facts in the text that `llvm-dwarfdump --all` printed for a fixture.
 *
 * Uses nothing of Hexana's DWARF readers, so that it can check the values their tests expect.
 */
internal class DwarfDumpText(private val lines: List<String>) {
    class Die(val offset: Int, val depth: Int, val unit: Int, val tag: String, val parent: Die?) {
        val attributes = mutableMapOf<String, String>()
        val children = mutableListOf<Die>()
        val ancestors: Sequence<Die> get() = generateSequence(parent) { it.parent }
    }

    data class Row(val address: Long, val line: Int, val file: String, val endOfSequence: Boolean)

    /** Function range and row of the README table; [removed] has the size of its code only. */
    data class Function(val name: String, val start: Int, val end: Int, val removed: Boolean)

    val dies: List<Die> = readDies()
    private val dieAt = dies.associateBy { it.offset }
    private val addressTables: List<List<Long>> = readAddressTables()
    val rows: List<Row> = readRows()

    /** Subprograms with an address, in the order of the dump. */
    val functions: List<Function> = functionDies().map { die ->
        val low = die.attributes.getValue("low_pc")
        val start = if (low == "dead code") 0 else hex(low)
        Function(nameOf(die)!!, start, hex(die.attributes.getValue("high_pc")), removed = start == 0)
    }

    /** What `expected.tsv` must contain, as kind, function, name and value separated by tabs. */
    fun facts(): List<String> {
        val linked = functionDies().zip(functions)
        return linked.flatMap { (die, function) -> if (function.removed) listOf(removedFact(function)) else functionFacts(die, function) } +
            dies.filter { it.tag == "variable" && it.parent?.tag == "compile_unit" && "location" in it.attributes }
                .map { fact("global", "-", nameOf(it), location(it)) } +
            dies.filter { it.tag == "enumerator" }
                .map { fact("enum-value", nameOf(it.parent!!)!!, nameOf(it), it.attributes.getValue("const_value")) }
    }

    /** Own variables of a function with their location; those of inlined calls are left out. */
    fun variablesOf(function: String): Map<String, String> =
        variables(functionDies().single { nameOf(it) == function }).filter { inlinedCallOf(it) == null }
            .associate { nameOf(it)!! to location(it) }

    private fun removedFact(function: Function) = fact("function", function.name, "-", "removed")

    private fun functionFacts(die: Die, function: Function): List<String> {
        val range = "0x${function.start.toString(16)}-0x${function.end.toString(16)}"
        val own = fact("function", function.name, "-", "$range ${expression(die, die.attributes.getValue("frame_base"))}")
        val calls = descendants(die).filter { it.tag == "inlined_subroutine" }
            .map { fact("inlined-call", function.name, nameOf(it), it.attributes.getValue("call_line")) }
        return listOf(own) + calls + variables(die).map { variable ->
            val call = inlinedCallOf(variable)
            if (call == null) fact("variable", function.name, nameOf(variable), location(variable))
            else fact("inlined-variable", "${function.name}/${nameOf(call)}", nameOf(variable), location(variable))
        }
    }

    private fun fact(kind: String, function: String, name: String?, value: String) = listOf(kind, function, name, value).joinToString("\t")

    private fun functionDies() = dies.filter { it.tag == "subprogram" && "low_pc" in it.attributes }

    private fun variables(die: Die) = descendants(die).filter { it.tag == "variable" || it.tag == "formal_parameter" }

    private fun descendants(die: Die): List<Die> = die.children.flatMap { listOf(it) + descendants(it) }

    private fun inlinedCallOf(die: Die): Die? = die.ancestors.firstOrNull { it.tag == "inlined_subroutine" }

    private fun nameOf(die: Die): String? {
        val own = die.attributes["name"]
        if (own != null) return own.removeSurrounding("\"")
        val origin = die.attributes["abstract_origin"] ?: die.attributes["specification"] ?: return null
        return nameOf(dieAt.getValue(hex(origin.substringBefore(' '))))
    }

    /** `none` without the attribute, `unread` for a location list. */
    private fun location(die: Die): String = die.attributes["location"]?.let { expression(die, it) } ?: "none"

    private fun expression(die: Die, text: String): String {
        if (!text.startsWith("DW_OP_")) return "unread"
        val words = text.substringBefore(',').split(' ')
        return when (words[0]) {
            "DW_OP_fbreg" -> "fbreg${words[1]}"
            "DW_OP_addr" -> "0x${hex(words[1]).toString(16)}"
            "DW_OP_addrx" -> "0x${addressTables[die.unit][hex(words[1])].toString(16)}"
            "DW_OP_WASM_location" -> (if (words[1] == "0x0") "local" else "global") + hex(words[2])
            else -> text
        }
    }

    private fun readDies(): List<Die> {
        val result = mutableListOf<Die>()
        val open = ArrayDeque<Die>()
        var unit = -1
        for (line in section(".debug_info")) {
            if ("Compile Unit:" in line) unit++
            val header = DIE.matchEntire(line)
            if (header != null) {
                val (offset, indent, tag) = header.destructured
                val depth = indent.length / 2
                while (open.isNotEmpty() && open.last().depth >= depth) open.removeLast()
                val die = Die(offset.toInt(16), depth, unit, tag, open.lastOrNull())
                die.parent?.children?.add(die)
                open.addLast(die)
                result += die
                continue
            }
            val (name, value) = ATTRIBUTE.matchEntire(line)?.destructured ?: continue
            // A list goes on in the next lines, its first line has no closing bracket.
            result.last().attributes[name] = value.removeSuffix(")")
        }
        return result
    }

    private fun readAddressTables(): List<List<Long>> {
        val tables = mutableListOf<MutableList<Long>>()
        for (line in section(".debug_addr")) {
            if (line.startsWith("Addrs:")) tables += mutableListOf<Long>()
            else if (line.startsWith("0x")) tables.last() += line.removePrefix("0x").toLong(16)
        }
        return tables
    }

    private fun readRows(): List<Row> {
        val result = mutableListOf<Row>()
        var files = mutableMapOf<Int, String>()
        var file = 0
        for (line in section(".debug_line")) {
            if (line.startsWith("debug_line[")) files = mutableMapOf()
            FILE_INDEX.matchEntire(line)?.let { file = it.groupValues[1].toInt() }
            FILE_NAME.matchEntire(line)?.let { files.getOrPut(file) { it.groupValues[1] } }
            val words = line.trim().split(Regex(" +"))
            if (!line.startsWith("0x") || words.size < 4) continue
            val address = words[0].removePrefix("0x").toLong(16)
            result += Row(address, words[1].toInt(), files.getValue(words[3].toInt()), "end_sequence" in words)
        }
        return result
    }

    private fun section(name: String): List<String> = lines.dropWhile { it != "$name contents:" }.drop(1)
        .takeWhile { !SECTION.matches(it) }

    private fun hex(text: String): Int = text.removePrefix("0x").toInt(16)

    private companion object {
        val SECTION = Regex("""\.debug_\w+ contents:""")
        val DIE = Regex("""0x([0-9a-f]{8}): ( *)DW_TAG_(\w+)""")
        val ATTRIBUTE = Regex("""\s+DW_AT_(\w+)\t\((.*)""")
        val FILE_INDEX = Regex("""file_names\[ *(\d+)]:""")
        val FILE_NAME = Regex("""\s+name: "(.*)"""")
    }
}
