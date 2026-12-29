package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase

/** Each row of the table in [addressBreakpointOutcome]: only an id with all locations resolved counts as set. */
class AddressBreakpointOutcomeTest : UsefulTestCase() {

    fun testNoAnswerInTime() = assertOutcome(null, id = null, resolved = false, error = "LLDB did not answer in time")

    fun testCommandFailed_keepsLldbsText() = assertOutcome(
        LldbAnswer(error = "error: invalid address"), id = null, resolved = false, error = "error: invalid address",
    )

    fun testCommandFailed_keepsTheId() = assertOutcome(
        LldbAnswer(error = "error: boom", breakpointId = 3, locations = 1, resolvedLocations = 1),
        id = 3, resolved = false, error = "error: boom",
    )

    fun testNoId() = assertOutcome(
        LldbAnswer(output = "something else"), id = null, resolved = false, error = "LLDB did not confirm the breakpoint",
    )

    /** "Breakpoint 9:" in the text is no proof: the id is a field of its own. */
    fun testIdOnlyInTheText() = assertOutcome(
        LldbAnswer(output = "Breakpoint 9: where = x", locations = 1, resolvedLocations = 1),
        id = null, resolved = false, error = "LLDB did not confirm the breakpoint",
    )

    fun testNoLocations_isPending() = assertOutcome(LldbAnswer(breakpointId = 4), id = 4, resolved = false, error = null)

    fun testUnresolvedLocation_isAnErrorThatKeepsTheId() {
        val error = "LLDB could not set the breakpoint in the program"
        assertOutcome(LldbAnswer(breakpointId = 5, locations = 1, resolvedLocations = 0), id = 5, resolved = false, error = error)
        assertOutcome(LldbAnswer(breakpointId = 5, locations = 2, resolvedLocations = 1), id = 5, resolved = false, error = error)
    }

    fun testAllLocationsResolved() {
        assertOutcome(LldbAnswer(breakpointId = 6, locations = 1, resolvedLocations = 1), id = 6, resolved = true, error = null)
        assertOutcome(LldbAnswer(breakpointId = 6, locations = 2, resolvedLocations = 2), id = 6, resolved = true, error = null)
    }

    private fun assertOutcome(answer: LldbAnswer?, id: Int?, resolved: Boolean, error: String?) =
        assertEquals(AddressBreakpointOutcome(id, resolved, error), addressBreakpointOutcome(answer))
}
