package org.jetbrains.hexana.run

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The values of `run-values.tsv`, which the README of the fixtures and manual checks use, are what a real run has. The
 * locations come from `expected.tsv`, so no debug info is read here.
 *
 * Reported as skipped when `node` is not on PATH.
 */
class FixtureRunValuesTest {

    @Test
    fun valuesWithoutOptimization() = checkValues("c-dwarf5-O0", expectedCount = 14)

    @Test
    fun valuesWithOptimization() = checkValues("c-dwarf5-O2", expectedCount = 4)

    @Test
    fun valuesInTwoUnits() = checkValues("c-dwarf5-two-units", expectedCount = 16)

    @Test
    fun valuesInCodeFromAHeader() = checkValues("c-dwarf5-header", expectedCount = 4)

    private fun checkValues(fixture: String, expectedCount: Int) {
        assumeTrue("node is not on PATH", nodeAvailable("FixtureRunValuesTest"))
        val codeStart = WasmDebugFixtures.codeStart(WasmDebugFixtures.bytes(fixture)).toInt()
        val frameBases = WasmDebugFixtures.functions(fixture).associate { it.name to it.frameBase }
        val locations = WasmDebugFixtures.facts(fixture).filter { it.kind == "variable" }.associate { (it.function to it.name) to it.value }
        val rows = WasmDebugFixtures.runValues(fixture).filter { it.value != "unset" }.groupBy { it.offset }

        val actual = mutableMapOf<WasmDebugFixtures.RunValue, String>()
        val stops = mutableSetOf<Int>()
        debugInNode(WasmDebugFixtures.file(fixture), "instance.exports['_start']()", rows.keys.map { codeStart + it }) { cdp, frame ->
            val offset = pauseOffset(frame) - codeStart
            // A loop stops here again, with other values.
            if (!stops.add(offset)) return@debugInNode
            for (row in rows[offset].orEmpty()) {
                val location = locations.getValue(row.function to row.variable)
                actual[row] = valueAt(cdp, frame, location, frameBases.getValue(row.function)).toString()
            }
        }

        assertEquals("offsets of the first stops", rows.keys, stops)
        val expected = rows.values.flatten()
        assertEquals(expected.associateWith { it.value }, expected.associateWith { actual[it] })
        println("FixtureRunValuesTest: compared ${actual.size} values of $fixture with Node.js")
        assertEquals(expectedCount, actual.size)
    }

    /** The `int` at a [location] such as `local0`, or `fbreg+12` with a [frameBase] such as `local4`. */
    private suspend fun valueAt(cdp: CdpClient, frame: Map<String, Any?>, location: String, frameBase: String): Int {
        suspend fun local(name: String): Long =
            checkNotNull(wasmLocalValue(cdp, localScopeObjectId(frame), name.removePrefix("local").toInt())) { name }
        if (location.startsWith("local")) return local(location).toInt()
        val address = local(frameBase) + location.removePrefix("fbreg").toLong()
        val littleEndian = readMemoryHex(cdp, frame["callFrameId"] as String, address, 4).chunked(2)
        return littleEndian.reversed().joinToString("").toLong(16).toInt()
    }
}
