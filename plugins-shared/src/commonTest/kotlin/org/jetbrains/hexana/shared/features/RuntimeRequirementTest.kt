package org.jetbrains.hexana.shared.features

import org.jetbrains.hexana.wasm.analysis.WasmProposal
import org.jetbrains.hexana.wasm.analysis.WasmProposal.BranchHinting
import org.jetbrains.hexana.wasm.analysis.WasmProposal.BulkMemoryOperations
import org.jetbrains.hexana.wasm.analysis.WasmProposal.ExtendedNameSection
import org.jetbrains.hexana.wasm.analysis.WasmProposal.GarbageCollection
import org.jetbrains.hexana.wasm.analysis.WasmProposal.Memory64
import org.jetbrains.hexana.wasm.analysis.WasmProposal.MultiValue
import org.jetbrains.hexana.wasm.analysis.WasmProposal.SIMD
import org.jetbrains.hexana.wasm.analysis.WasmProposal.SignExtensionOps
import org.jetbrains.hexana.wasm.analysis.WasmProposal.TailCall
import org.jetbrains.hexana.wasm.analysis.WasmProposal.Threads
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Pins the per-runtime summary: which list each verdict lands in, the highest version, and the
 * exact text. `>=` is a promise, so it may appear only when every required proposal has a version.
 */
class RuntimeRequirementTest {

    private val memory64Note = "Requires flag `--wasm.Memory64=true`, experimental"

    // --- everything known ---

    @Test
    fun `the highest version wins when everything is known`() {
        assertRequirement(
            requirement(""" "gc": "25.1", "simd": "24.1" """, GarbageCollection, SIMD),
            summary = "Runs on R >= 25.1.",
            minimumVersion = "25.1",
        )
    }

    @Test
    fun `versions are compared as numbers`() {
        assertRequirement(
            requirement(""" "gc": "9.1", "simd": "25.1" """, GarbageCollection, SIMD),
            summary = "Runs on R >= 25.1.",
            minimumVersion = "25.1",
        )
        assertRequirement(
            requirement(""" "gc": "25.1", "simd": "9.1" """, GarbageCollection, SIMD),
            summary = "Runs on R >= 25.1.",
            minimumVersion = "25.1",
        )
    }

    /** `Unsupported` with a landing version is a version requirement, not "never runs". */
    @Test
    fun `a declared version below the requirement does not change it`() {
        assertRequirement(
            requirement(""" "gc": "25.1", "simd": "24.1" """, GarbageCollection, SIMD, declaredVersion = "24.0"),
            summary = "Runs on R >= 25.1.",
            minimumVersion = "25.1",
        )
    }

    // --- missing data ---

    @Test
    fun `missing data is named and the known version is only a lower bound`() {
        assertRequirement(
            requirement(""" "gc": "25.1" """, GarbageCollection, TailCall),
            summary = "Minimum R version is unknown: no data for Tail call. Other proposals need at least 25.1.",
            minimumVersion = "25.1",
            unknown = listOf(TailCall),
        )
    }

    @Test
    fun `an explicit null cell and an absent cell both read as no data at all`() {
        for (cells in listOf(""" "tailCall": null """, "")) {
            assertRequirement(
                requirement(cells, TailCall),
                summary = "Minimum R version is unknown: no data for any proposal this module uses.",
                minimumVersion = null,
                unknown = listOf(TailCall),
                hasAnyData = false,
            )
        }
    }

    @Test
    fun `a runtime missing from the catalog reads as no data at all`() {
        val evaluated = evaluate(catalog("R" to ""), listOf(RuntimeTarget("Foo", "1.0")), GarbageCollection, TailCall)
        assertRequirement(
            runtimeRequirements(evaluated).single(),
            runtime = "Foo",
            summary = "Minimum Foo version is unknown: no data for any proposal this module uses.",
            minimumVersion = null,
            unknown = listOf(TailCall, GarbageCollection),
            hasAnyData = false,
        )
    }

    // --- flags ---

    /** Entries are separated by semicolons because upstream notes contain commas. */
    @Test
    fun `flags are listed with their upstream notes verbatim`() {
        assertRequirement(
            requirement(""" "memory64": ["flag", "$memory64Note"], "threads": "flag" """, Memory64, Threads),
            summary = "Runs on R only with flags. Flags: Memory64 ($memory64Note); Threads.",
            minimumVersion = null,
            flagged = listOf(Memory64 to memory64Note, Threads to null),
        )
    }

    @Test
    fun `a flag next to versioned proposals gives a lower bound`() {
        assertRequirement(
            requirement(""" "gc": "25.1", "memory64": ["flag", "$memory64Note"] """, GarbageCollection, Memory64),
            summary = "Runs on R only with flags, version at least 25.1. Flags: Memory64 ($memory64Note).",
            minimumVersion = "25.1",
            flagged = listOf(Memory64 to memory64Note),
        )
    }

    @Test
    fun `missing data outranks a flag and the flag is still listed`() {
        assertRequirement(
            requirement(
                """ "gc": "25.1", "memory64": ["flag", "$memory64Note"] """,
                GarbageCollection, TailCall, Memory64,
            ),
            summary = "Minimum R version is unknown: no data for Tail call. Other proposals need at least 25.1. " +
                "Flags: Memory64 ($memory64Note).",
            minimumVersion = "25.1",
            unknown = listOf(TailCall),
            flagged = listOf(Memory64 to memory64Note),
        )
    }

    // --- support without a version ---

    @Test
    fun `support without a recorded version makes no version claim`() {
        assertRequirement(
            requirement(""" "signExtensions": true, "multiValue": true """, SignExtensionOps, MultiValue),
            summary = "Runs on R. No version is recorded for Sign-extension operators, Multi-value.",
            minimumVersion = null,
            unversioned = listOf(SignExtensionOps, MultiValue),
        )
    }

    @Test
    fun `support without a version next to versioned proposals gives a lower bound`() {
        assertRequirement(
            requirement(""" "signExtensions": true, "bulkMemory": "0.20" """, SignExtensionOps, BulkMemoryOperations),
            summary = "Runs on R, version at least 0.20. No version is recorded for Sign-extension operators.",
            minimumVersion = "0.20",
            unversioned = listOf(SignExtensionOps),
        )
    }

    @Test
    fun `the extra sentences keep a fixed order`() {
        assertRequirement(
            requirement(
                """ "multiValue": true, "threads": "flag", "branchHinting": "flag" """,
                MultiValue, Threads, BranchHinting,
            ),
            summary = "Runs on R only with flags. Flags: Threads. No version is recorded for Multi-value. " +
                "Not required to run: Branch hinting.",
            minimumVersion = null,
            flagged = listOf(Threads to null),
            unversioned = listOf(MultiValue),
            notRequired = listOf(BranchHinting),
        )
    }

    // --- not supported ---

    /** No version or flag makes the module run there, so nothing else is worth saying. */
    @Test
    fun `an unsupported proposal outranks missing data and flags`() {
        assertRequirement(
            requirement(
                """ "gc": "25.1", "tailCall": false, "memory64": "flag" """,
                SIMD, TailCall, GarbageCollection, Memory64,
            ),
            summary = "Does not run on R: no support for Tail call.",
            minimumVersion = "25.1",
            unsupported = listOf(TailCall),
            unknown = listOf(SIMD),
            flagged = listOf(Memory64 to null),
        )
    }

    // --- custom-section proposals: a runtime may ignore them ---

    @Test
    fun `an extended name section without data does not hide the version`() {
        assertRequirement(
            requirement(""" "gc": "25.1" """, GarbageCollection, ExtendedNameSection),
            summary = "Runs on R >= 25.1. Not required to run: Extended name section.",
            minimumVersion = "25.1",
            notRequired = listOf(ExtendedNameSection),
        )
    }

    @Test
    fun `branch hinting behind a flag does not require the flag`() {
        assertRequirement(
            requirement(
                """ "gc": "47", "branchHinting": ["flag", "Requires flag"] """,
                GarbageCollection, BranchHinting,
            ),
            summary = "Runs on R >= 47. Not required to run: Branch hinting.",
            minimumVersion = "47",
            notRequired = listOf(BranchHinting),
        )
    }

    @Test
    fun `a custom-section proposal never raises the version`() {
        val cells = """ "gc": "25.1", "branchHinting": "99" """
        assertRequirement(
            requirement(cells, GarbageCollection, BranchHinting),
            summary = "Runs on R >= 25.1.",
            minimumVersion = "25.1",
        )
        // Too old for the hints: named, since it explains the tinted cell, but still not required.
        assertRequirement(
            requirement(cells, GarbageCollection, BranchHinting, declaredVersion = "30"),
            summary = "Runs on R >= 25.1. Not required to run: Branch hinting.",
            minimumVersion = "25.1",
            notRequired = listOf(BranchHinting),
        )
    }

    @Test
    fun `a module with only custom-section proposals has no minimum version`() {
        assertRequirement(
            requirement("", ExtendedNameSection),
            summary = "No minimum R version: this module uses no proposal that a runtime must support. " +
                "Not required to run: Extended name section.",
            minimumVersion = null,
            notRequired = listOf(ExtendedNameSection),
            hasAnyData = false,
        )
        assertRequirement(
            requirement(""" "extendedNameSection": "12" """, ExtendedNameSection),
            summary = "No minimum R version: this module uses no proposal that a runtime must support.",
            minimumVersion = null,
        )
    }

    @Test
    fun `the not-required sentence also follows a does-not-run line`() {
        assertRequirement(
            requirement(""" "gc": false """, GarbageCollection, ExtendedNameSection),
            summary = "Does not run on R: no support for Garbage collection. Not required to run: Extended name section.",
            minimumVersion = null,
            unsupported = listOf(GarbageCollection),
            notRequired = listOf(ExtendedNameSection),
        )
    }

    // --- shape of the result ---

    @Test
    fun `no proposals yields no requirements`() {
        assertEquals(emptyList(), runtimeRequirements(emptyList()))
    }

    @Test
    fun `no declared targets yields no requirements`() {
        val evaluated = evaluate(catalog("R" to """ "gc": "25.1" """), emptyList(), GarbageCollection)
        assertEquals(emptyList(), runtimeRequirements(evaluated))
    }

    @Test
    fun `each target gets its own entry in declaration order`() {
        val catalog = catalog("A" to """ "gc": "25.1" """, "B" to """ "gc": "47", "tailCall": "22" """)
        val targets = listOf(RuntimeTarget("B"), RuntimeTarget("A", "24.0"))
        assertEquals(
            listOf(
                "Runs on B >= 47.",
                "Minimum A version is unknown: no data for Tail call. Other proposals need at least 25.1.",
            ),
            runtimeRequirements(evaluate(catalog, targets, GarbageCollection, TailCall)).map { it.summary },
        )
    }

    /** A catalog of [runtimes], each a name and the JSON members of its `features` object. */
    private fun catalog(vararg runtimes: Pair<String, String>): WasmFeatureCatalog {
        val entries = runtimes.joinToString(",") { (name, cells) -> """ "$name": { "features": { $cells } } """ }
        return assertNotNull(WasmFeatureCatalog.parse("""{ "features": {}, "browsers": { $entries } }"""))
    }

    private fun evaluate(
        catalog: WasmFeatureCatalog,
        targets: List<RuntimeTarget>,
        vararg proposals: WasmProposal,
    ): List<ProposalCompatibility> =
        WasmRuntimeCompatibility(catalog, RuntimeTargets(targets)).evaluate(proposals.toList())

    /** The requirement of a single runtime `R` whose catalog cells are [cells]. */
    private fun requirement(
        cells: String,
        vararg proposals: WasmProposal,
        declaredVersion: String? = null,
    ): RuntimeRequirement =
        runtimeRequirements(evaluate(catalog("R" to cells), listOf(RuntimeTarget("R", declaredVersion)), *proposals)).single()

    private fun assertRequirement(
        actual: RuntimeRequirement,
        summary: String,
        minimumVersion: String?,
        runtime: String = "R",
        unsupported: List<WasmProposal> = emptyList(),
        unknown: List<WasmProposal> = emptyList(),
        flagged: List<Pair<WasmProposal, String?>> = emptyList(),
        unversioned: List<WasmProposal> = emptyList(),
        notRequired: List<WasmProposal> = emptyList(),
        hasAnyData: Boolean = true,
    ) {
        assertEquals(summary, actual.summary)
        assertEquals(runtime, actual.runtime)
        assertEquals(minimumVersion, actual.minimumVersion, "minimumVersion")
        assertEquals(unsupported, actual.unsupported, "unsupported")
        assertEquals(unknown, actual.unknown, "unknown")
        assertEquals(flagged, actual.flagged.map { it.proposal to it.note }, "flagged")
        assertEquals(unversioned, actual.unversioned, "unversioned")
        assertEquals(notRequired, actual.notRequired, "notRequired")
        assertEquals(hasAnyData, actual.hasAnyData, "hasAnyData")
    }
}
