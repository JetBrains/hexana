package org.jetbrains.hexana.shared.features

import org.jetbrains.hexana.wasm.analysis.WasmProposal

/**
 * What one declared runtime needs in order to run a module.
 *
 * Every fact comes from the upstream feature table. Where the table is silent or records no
 * version, [summary] says so instead of claiming a minimum version.
 */
class RuntimeRequirement(
    /** Runtime id, without the declared version. */
    val runtime: String,
    /** Highest recorded landing version. Complete only if the next four lists are empty. */
    val minimumVersion: String?,
    /** Upstream records `false`. */
    val unsupported: List<WasmProposal>,
    /** Upstream has no usable data. */
    val unknown: List<WasmProposal>,
    /** Upstream records `"flag"`. */
    val flagged: List<FlaggedProposal>,
    /** Upstream records `true`: supported, but in an unknown version. */
    val unversioned: List<WasmProposal>,
    /** Custom-section proposals whose verdict is not `Supported`. */
    val notRequired: List<WasmProposal>,
    /** `false` when every verdict is `Unknown`. */
    val hasAnyData: Boolean,
) {
    /**
     * The line shown for this runtime above the Compatibility table. `>=` appears only when
     * every required proposal has a recorded version; otherwise the version is "at least".
     */
    val summary: String
        get() {
            val flags = if (flagged.isEmpty()) "" else " Flags: ${flagged.joinToString("; ") { it.label }}."
            val noVersion = if (unversioned.isEmpty()) "" else " No version is recorded for ${names(unversioned)}."
            val verdict = when {
                unsupported.isNotEmpty() -> "Does not run on $runtime: no support for ${names(unsupported)}."
                unknown.isNotEmpty() -> {
                    val gap = if (hasAnyData) names(unknown) else "any proposal this module uses"
                    val lowerBound = minimumVersion?.let { " Other proposals need at least $it." }.orEmpty()
                    "Minimum $runtime version is unknown: no data for $gap.$lowerBound$flags$noVersion"
                }
                flagged.isNotEmpty() -> "Runs on $runtime only with flags${atLeast()}.$flags$noVersion"
                unversioned.isNotEmpty() -> "Runs on $runtime${atLeast()}.$noVersion"
                minimumVersion != null -> "Runs on $runtime >= $minimumVersion."
                else -> "No minimum $runtime version: this module uses no proposal that a runtime must support."
            }
            return if (notRequired.isEmpty()) verdict else "$verdict Not required to run: ${names(notRequired)}."
        }

    private fun atLeast(): String = minimumVersion?.let { ", version at least $it" }.orEmpty()

    private fun names(proposals: List<WasmProposal>): String = proposals.joinToString(", ") { it.displayName }
}

/** A proposal that needs a flag, with the upstream [note] that usually names it. */
class FlaggedProposal(val proposal: WasmProposal, val note: String?) {
    internal val label: String
        get() = if (note == null) proposal.displayName else "${proposal.displayName} ($note)"
}

/**
 * Whether the proposal lives only in a custom section. The core spec lets a runtime ignore
 * custom sections, so a module runs without support for these.
 */
internal val WasmProposal.isCustomSectionOnly: Boolean
    get() = this == WasmProposal.BranchHinting || this == WasmProposal.ExtendedNameSection

/** One entry per declared target, in declaration order; empty for no proposals or no targets. */
fun runtimeRequirements(proposals: List<ProposalCompatibility>): List<RuntimeRequirement> {
    val targets = proposals.firstOrNull()?.statuses.orEmpty()
    // Every proposal lists its statuses in target order, so an index identifies the target.
    return targets.mapIndexed { index, target ->
        runtimeRequirement(target.runtime, proposals.map { it.proposal to it.statuses[index] })
    }
}

private fun runtimeRequirement(
    runtime: String,
    statuses: List<Pair<WasmProposal, ProposalRuntimeStatus>>,
): RuntimeRequirement {
    var minimumVersion: String? = null
    val unsupported = mutableListOf<WasmProposal>()
    val unknown = mutableListOf<WasmProposal>()
    val flagged = mutableListOf<FlaggedProposal>()
    val unversioned = mutableListOf<WasmProposal>()
    val notRequired = mutableListOf<WasmProposal>()
    for ((proposal, status) in statuses) {
        val since = status.sinceVersion
        when {
            proposal.isCustomSectionOnly -> if (status.support != FeatureSupport.Supported) notRequired += proposal
            status.support == FeatureSupport.Unknown -> unknown += proposal
            status.support == FeatureSupport.FlagRequired -> flagged += FlaggedProposal(proposal, status.note)
            // Also when the declared version is too old: that is a version to upgrade to, not "never runs".
            since != null -> if (minimumVersion.let { it == null || compareRuntimeVersions(since, it) > 0 }) minimumVersion = since
            status.support == FeatureSupport.Unsupported -> unsupported += proposal
            else -> unversioned += proposal
        }
    }
    return RuntimeRequirement(
        runtime = runtime,
        minimumVersion = minimumVersion,
        unsupported = unsupported,
        unknown = unknown,
        flagged = flagged,
        unversioned = unversioned,
        notRequired = notRequired,
        hasAnyData = statuses.any { (_, status) -> status.support != FeatureSupport.Unknown },
    )
}
