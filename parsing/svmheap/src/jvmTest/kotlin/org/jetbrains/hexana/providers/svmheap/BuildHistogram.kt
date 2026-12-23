package org.jetbrains.hexana.providers.svmheap

/**
 * The `=== Total ===` section of the `-H:+PrintHeapHistogram` build output, keyed by class name as printed there. The sections
 * before it repeat the same classes per heap partition.
 */
internal fun parseTotalHistogram(text: String): Map<String, SvmTypeStatistics> {
    val rows = text.lineSequence()
        .dropWhile { !it.contains("=== Total ===") }
        .drop(1)
        .takeWhile { !it.trimStart().startsWith("===") }
        .mapNotNull { HISTOGRAM_ROW.matchEntire(it) }
        .map { row -> SvmTypeStatistics(row.groupValues[3], row.groupValues[1].toLong(), row.groupValues[2].toLong()) }
        .toList()
    // Like the reader, merge classes that share a name.
    return rows.groupBy { it.typeName }.mapValues { (name, same) ->
        SvmTypeStatistics(name, same.sumOf { it.count }, same.sumOf { it.shallowBytes })
    }
}

/** `[Ljava.lang.String;` to `java.lang.String[]`, `[[B` to `byte[][]`; other names are unchanged. */
internal fun histogramName(hubName: String): String {
    val dimensions = hubName.takeWhile { it == '[' }.length
    if (dimensions == 0) return hubName
    val element = hubName.drop(dimensions)
    val name = PRIMITIVE_NAMES[element] ?: element.removePrefix("L").removeSuffix(";")
    return name + "[]".repeat(dimensions)
}

/** Count, size, size percentage, cumulative percentage, class name. */
private val HISTOGRAM_ROW = Regex("""\s*(\d+)\s+(\d+)\s+[\d.,]+%?\s+[\d.,]+%?\s+(\S.*?)\s*""")

private val PRIMITIVE_NAMES = mapOf(
    "Z" to "boolean", "B" to "byte", "S" to "short", "C" to "char", "I" to "int", "J" to "long", "F" to "float", "D" to "double",
)
