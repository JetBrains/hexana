package org.jetbrains.hexana.run

/** Without a line table a Node.js or browser session loses the lines, and nothing else. */
class CdpUnreadLineTableTest : CdpSessionTestCase() {

    fun testVariablesWithoutAnyLineTable() = assertSameVariables("c-dwarf5-O0", "broken/line-table", "add" to 0x42, "mix" to 0xc8)

    fun testVariablesWithoutOneLineTable() =
        assertSameVariables("c-dwarf5-two-units", "broken/one-line-table", "add_twice" to 0x3ba, "add_thrice" to 0x468, "add" to 0x42)

    fun testInlinedCallWithoutAnyLineTable() = assertInlinedCall(
        "c-dwarf5-O0", "broken/line-table", "classify", 0x190,
        intact = listOf("scale (inlined):9", "classify:35"),
        broken = listOf("scale (inlined)", "classify"),
    )

    fun testInlinedCallWithoutOneLineTable() = assertInlinedCall(
        "c-dwarf5-two-units", "broken/one-line-table", "add_twice", 0x396,
        intact = listOf("widen (inlined):6", "add_twice:10"),
        broken = listOf("widen (inlined)", "add_twice"),
    )

    private fun assertSameVariables(intact: String, broken: String, vararg stops: Pair<String, Int>) {
        val expected = attached(intact) { session -> stops.map { session.framesAt(it.first, it.second).single().variableRows() } }
        val actual = attached(broken) { session -> stops.map { session.framesAt(it.first, it.second).single().variableRows() } }
        for ((index, stop) in stops.withIndex()) {
            assertEquals(stop.first, expected[index], actual[index])
            // Every variable once, and no local of the compiler under the name of one.
            val names = WasmDebugFixtures.facts(intact).filter { it.kind == "variable" && it.function == stop.first }.map { it.name }
            assertSameElements(actual[index].map { it.substringBefore(" = ") }, names)
        }
    }

    private fun assertInlinedCall(
        intactModule: String,
        brokenModule: String,
        function: String,
        offset: Int,
        intact: List<String>,
        broken: List<String>,
    ) {
        val expected = attached(intactModule) { framesAndVariables(it, function, offset) }
        val actual = attached(brokenModule) { framesAndVariables(it, function, offset) }
        assertEquals(intact, expected.first)
        assertEquals(broken, actual.first)
        assertEquals(expected.second, actual.second)
    }

    private fun framesAndVariables(session: FakeCdpSession, function: String, offset: Int): Pair<List<String>, List<List<String>>> {
        val frames = session.framesAt(function, offset)
        return frames.map { it.title() } to frames.map { it.variableRows() }
    }
}
