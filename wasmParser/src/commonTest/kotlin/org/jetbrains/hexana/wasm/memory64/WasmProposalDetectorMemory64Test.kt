package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.analysis.WasmProposal
import org.jetbrains.hexana.wasm.analysis.WasmProposalDetector
import kotlin.test.Test
import kotlin.test.assertContains

/**
 * Proposal detection for 64-bit memories and tables, including Threads for `shared` on i64 limits.
 */
class WasmProposalDetectorMemory64Test {

    @Test
    fun `limits fixture reports memory64 threads custom page sizes and multiple memories`() = runTest {
        val f = parseFixture(Memory64Fixtures.LIMITS)
        val proposals = WasmProposalDetector.detect(f.module, f.buffer)
        assertContains(proposals, WasmProposal.Memory64)
        assertContains(proposals, WasmProposal.CustomPageSizes)
        assertContains(proposals, WasmProposal.MultipleMemories)
        assertContains(proposals, WasmProposal.Threads, "the shared i64 memory import must report Threads: $proposals")
    }

    @Test
    fun `table64-only module reports memory64`() = runTest {
        val f = parseFixture(Memory64Fixtures.TABLE64_DISPATCH)
        val proposals = WasmProposalDetector.detect(f.module, f.buffer)
        assertContains(proposals, WasmProposal.Memory64, "a 64-bit table alone must report Memory64: $proposals")
    }
}
