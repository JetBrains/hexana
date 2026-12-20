package org.jetbrains.hexana.mcp.tools

import org.junit.Test
import java.security.MessageDigest
import kotlin.test.assertEquals

class HexanaToolCompatibilityTest {
    private val baseline = CompatibilityAuthorities()

    @Test
    fun `semantic contract fingerprint is reviewed independently`() {
        assertFingerprint("semantic", semanticSnapshot(baseline.semanticContracts), EXPECTED_SEMANTIC)
    }

    @Test
    fun `IDEA authority fingerprint is reviewed independently`() {
        assertFingerprint("IDEA", ideaSnapshot(baseline.ideaTools), EXPECTED_IDEA)
    }

    @Test
    fun `standalone authority fingerprint is reviewed independently`() {
        assertFingerprint("standalone", standaloneSnapshot(baseline.standaloneAuthority), EXPECTED_STANDALONE)
    }

    @Test
    fun `MCPB fingerprint follows standalone default membership`() {
        assertFingerprint("MCPB", mcpbSnapshot(baseline.mcpProducts.resolve(baseline.mcpbBinding).toolIds), EXPECTED_MCPB)
    }

    @Test
    fun `MCP product metadata fingerprint is reviewed independently`() {
        assertFingerprint("MCP products", mcpProductsSnapshot(baseline.mcpProducts), EXPECTED_MCP_PRODUCTS)
    }

    @Test
    fun `CLI registry fingerprint is reviewed independently`() {
        assertFingerprint("CLI", cliSnapshot(baseline.cliTools), EXPECTED_CLI)
    }

    @Test
    fun `per-product fingerprints are reviewed independently`() {
        assertFingerprint("hexana-cli", productSnapshot(HexanaCliProductRegistry.product(HexanaCliProductSpec.id)!!, baseline.cliTools), EXPECTED_HEXANA_CLI)
        assertFingerprint(
            "hexana-cli-script",
            productSnapshot(HexanaCliProductRegistry.product(HexanaCliScriptProductSpec.id)!!, baseline.cliTools),
            EXPECTED_HEXANA_CLI_SCRIPT,
        )
    }

    @Test
    fun `CLI membership-only mutation affects only CLI and product snapshots`() {
        val mutated = baseline.cliTools.map { tool ->
            if (tool.name == "summarize_binary") {
                tool.copy(
                    binding = tool.binding.copy(
                        products = tool.binding.products + HexanaCliScriptProductSpec.id,
                    )
                )
            } else {
                tool
            }
        }

        assertOnlySnapshotsChanged(
            baseline.copy(cliTools = mutated),
            "CLI",
            HexanaCliScriptProductSpec.id.value,
        )
    }

    @Test
    fun `repeatable CLI parameter cardinality and cap affect CLI fingerprint`() {
        fun withCap(cap: Int) = baseline.copy(cliTools = baseline.cliTools.map { tool ->
            if (tool.name != "run_script_suite") return@map tool
            val model = requireNotNull(tool.binding.inputModel)
            tool.copy(binding = tool.binding.copy(inputModel = model.copy(params = model.params.map { param ->
                param.copy(cliOption = "--fixture-files", cardinality = CliParameterCardinality.Repeatable,
                    maxOccurrences = cap)
            })))
        })
        assertOnlySnapshotsChanged(withCap(2), "CLI")
        assertOnlySnapshotsChanged(withCap(3), "CLI")
    }

    @Test
    fun `IDEA membership-only mutation affects only IDEA snapshot`() {
        assertOnlySnapshotsChanged(
            baseline.copy(ideaTools = baseline.ideaTools.dropLast(1)),
            "IDEA",
        )
    }

    @Test
    fun `standalone invocation variant and typed metadata mutations affect only standalone snapshot`() {
        fun mutateTypedInvocation(
            transform: (StandaloneInvocationSpec.TypedRequest) -> StandaloneInvocationSpec,
        ) = baseline.standaloneAuthority.copy(
            registrations = baseline.standaloneAuthority.registrations.map { tool ->
                if (tool.id != ListFunctionsToolId) return@map tool
                val invocation = tool.standaloneInvocation as? StandaloneInvocationSpec.TypedRequest
                    ?: error("Expected a typed standalone invocation for ${tool.id}")
                tool.copy(binding = tool.binding.copy(invocation = transform(invocation)))
            }
        )

        assertOnlySnapshotsChanged(
            baseline.copy(standaloneAuthority = mutateTypedInvocation { it.copy(requestTypeName = "ChangedRequest") }),
            "standalone",
        )
        assertOnlySnapshotsChanged(
            baseline.copy(standaloneAuthority = mutateTypedInvocation { it.copy(invalidInputMethodName = "changedInputFailure") }),
            "standalone",
        )
        assertOnlySnapshotsChanged(
            baseline.copy(standaloneAuthority = mutateTypedInvocation { StandaloneInvocationSpec.JsonArguments(it.methodName) }),
            "standalone",
        )
    }

    @Test
    fun `MCPB binding mutation affects only MCPB snapshot`() {
        assertOnlySnapshotsChanged(
            baseline.copy(mcpbBinding = McpProductProfileBinding(FixtureMcpProductSpec.id, FixtureMcpProductSpec.defaultProfileId)),
            "MCPB",
        )
    }

    @Test
    fun `MCP product metadata mutations affect only MCP product snapshot`() {
        fun withProduct(product: McpProductSpec) = baseline.copy(
            mcpProducts = McpProductRegistry(listOf(product, FixtureMcpProductSpec)),
        )
        val advanced = HexanaMcpProductSpec.profile(ProfileId("advanced"))!!

        assertOnlySnapshotsChanged(withProduct(HexanaMcpProductSpec.copy(published = false)), "MCP products")
        assertOnlySnapshotsChanged(withProduct(HexanaMcpProductSpec.copy(defaultProfileId = ProfileId("advanced"))), "MCP products")
        assertOnlySnapshotsChanged(withProduct(HexanaMcpProductSpec.copy(profiles = HexanaMcpProductSpec.profiles.map { profile ->
            if (profile.id == advanced.id) profile.copy(id = ProfileId("expert"), aliases = setOf("expert")) else profile
        })), "MCP products")
        assertOnlySnapshotsChanged(withProduct(HexanaMcpProductSpec.copy(profiles = HexanaMcpProductSpec.profiles.map { profile ->
            if (profile.id == advanced.id) profile.copy(aliases = profile.aliases + "expert") else profile
        })), "MCP products")
        assertOnlySnapshotsChanged(withProduct(HexanaMcpProductSpec.copy(profiles = HexanaMcpProductSpec.profiles.map { profile ->
            if (profile.id == advanced.id) profile.copy(toolIds = profile.toolIds.dropLast(1)) else profile
        })), "MCP products")
    }

    @Test
    fun `IDEA and MCPB stay bound to hexana MCP default when runtime default changes`() {
        val changedProduct = HexanaMcpProductSpec.copy(defaultProfileId = ProfileId("advanced"))
        val changedProducts = McpProductRegistry(listOf(changedProduct, FixtureMcpProductSpec))

        assertEquals(McpProductProfileBinding(ProductId("hexana-mcp"), ProfileId("default")), HexanaIdeaMcpProfileBinding)
        assertEquals(McpProductProfileBinding(ProductId("hexana-mcp"), ProfileId("default")), HexanaMcpbProfileBinding)
        assertEquals(HexanaIdeaTools, resolveIdeaTools(changedProducts))
        assertEquals(HexanaMcpbTools, mcpbTools(productRegistry = changedProducts))
    }

    @Test
    fun `semantic summary mutation affects only semantic snapshot`() {
        val mutated = baseline.semanticContracts.map { contract ->
            if (contract.name == "summarize_binary") {
                contract.copy(summary = contract.summary + " Reviewed semantic change.")
            } else {
                contract
            }
        }

        assertOnlySnapshotsChanged(
            baseline.copy(semanticContracts = mutated),
            "semantic",
        )
    }

    private data class CompatibilityAuthorities(
        val semanticContracts: List<ToolSpec> = HexanaTools,
        val ideaTools: List<IdeaTool> = HexanaIdeaTools,
        val standaloneAuthority: StandaloneToolAuthority = HexanaStandaloneAuthority,
        val cliTools: List<CliTool> = HexanaCliTools,
        val mcpProducts: McpProductRegistry = HexanaMcpProductRegistry,
        val mcpbBinding: McpProductProfileBinding = HexanaMcpbProfileBinding,
    )

    private fun assertOnlySnapshotsChanged(
        mutated: CompatibilityAuthorities,
        vararg expectedChangedSnapshots: String,
    ) {
        val baselineHashes = snapshotHashes(baseline)
        val mutatedHashes = snapshotHashes(mutated)
        val changedSnapshots = baselineHashes.keys.filterTo(linkedSetOf()) { key ->
            baselineHashes.getValue(key) != mutatedHashes.getValue(key)
        }
        assertEquals(expectedChangedSnapshots.toSet(), changedSnapshots)
    }

    private fun snapshotHashes(authorities: CompatibilityAuthorities): Map<String, String> = buildMap {
        put("semantic", semanticSnapshot(authorities.semanticContracts).sha256())
        put("IDEA", ideaSnapshot(authorities.ideaTools).sha256())
        put("standalone", standaloneSnapshot(authorities.standaloneAuthority).sha256())
        put("MCPB", mcpbSnapshot(authorities.mcpProducts.resolve(authorities.mcpbBinding).toolIds).sha256())
        put("MCP products", mcpProductsSnapshot(authorities.mcpProducts).sha256())
        put("CLI", cliSnapshot(authorities.cliTools).sha256())
        HexanaCliProductRegistry.products.forEach { product ->
            put(product.id.value, productSnapshot(product, authorities.cliTools).sha256())
        }
    }

    private fun semanticSnapshot(contracts: List<ToolSpec>): String = buildString {
        appendLine("schemaVersion=${HexanaToolSchemaCompatibility.schemaVersion}")
        appendLine("policy=${HexanaToolSchemaCompatibility.policy.compatibilityText()}")
        contracts.forEachIndexed { index, tool ->
            val prefix = "contract[$index]"
            appendLine("$prefix.id=${tool.id.value}")
            appendLine("$prefix.summary=${tool.summary.compatibilityText()}")
            appendLine("$prefix.guidance=${tool.guidance.orEmpty().compatibilityText()}")
            appendClass("$prefix.input", tool.input)
            appendClass("$prefix.output", tool.output)
        }
    }

    private fun ideaSnapshot(tools: List<IdeaTool>): String = buildString {
        tools.forEachIndexed { index, tool ->
            appendLine("idea[$index].id=${tool.id.value}")
            tool.inputPattern?.let { appendLine("idea[$index].pattern=${it.compatibilityText()}") }
            tool.typedInvocation?.let { invocation ->
                appendLine("idea[$index].invocation=TypedRequest")
                appendLine("idea[$index].requestType=${invocation.requestTypeName}")
                appendLine("idea[$index].source=${invocation.source.kind}:${invocation.source.field.name}")
                appendLine("idea[$index].fields=${invocation.fields.joinToString { it.name }}")
                if (invocation.halfOpenRanges.isNotEmpty()) {
                    appendLine("idea[$index].halfOpenRanges=${invocation.halfOpenRanges.joinToString { it.name }}")
                }
                if (invocation.zeroWhenNull.isNotEmpty()) {
                    appendLine("idea[$index].zeroWhenNull=${invocation.zeroWhenNull.joinToString { it.name }}")
                }
            }
            appendLine("idea[$index].handler=${tool.handlerFqn}")
        }
    }

    private fun standaloneSnapshot(authority: StandaloneToolAuthority): String = buildString {
        appendLine("default=${authority.profile(ProfileId("default")).toolIds.joinToString { it.value }}")
        appendLine("advanced=${authority.profile(ProfileId("advanced")).toolIds.joinToString { it.value }}")
        appendLine("scripting=${authority.profile(ProfileId("scripting")).toolIds.joinToString { it.value }}")
        authority.registrations.forEachIndexed { index, tool ->
            appendLine("standalone[$index].id=${tool.id.value}")
            appendLine("standalone[$index].handler=${tool.standaloneInvocation.methodName}")
            when (val invocation = tool.standaloneInvocation) {
                is StandaloneInvocationSpec.JsonArguments -> {
                    appendLine("standalone[$index].invocation=jsonArguments")
                }
                is StandaloneInvocationSpec.TypedRequest -> {
                    appendLine("standalone[$index].invocation=typedRequest")
                    appendLine("standalone[$index].requestType=${invocation.requestTypeName}")
                    appendLine("standalone[$index].invalidInputHandler=${invocation.invalidInputMethodName}")
                    if (invocation.halfOpenRanges.isNotEmpty()) {
                        appendLine("standalone[$index].halfOpenRanges=${invocation.halfOpenRanges.joinToString { it.name }}")
                    }
                }
            }
        }
    }

    private fun mcpbSnapshot(ids: List<ToolId>): String = buildString {
        ids.forEachIndexed { index, id ->
            appendLine("mcpb[$index].id=${id.value}")
        }
    }

    private fun mcpProductsSnapshot(products: McpProductRegistry): String = buildString {
        products.products.sortedBy { it.id.value }.forEach { product ->
            val prefix = "mcpProduct[${product.id.value}]"
            appendLine("$prefix.id=${product.id.value}")
            appendLine("$prefix.published=${product.published}")
            appendLine("$prefix.defaultProfileId=${product.defaultProfileId.value}")
            product.profiles.sortedBy { it.id.value }.forEach { profile ->
                val profilePrefix = "$prefix.profile[${profile.id.value}]"
                appendLine("$profilePrefix.id=${profile.id.value}")
                appendLine("$profilePrefix.aliases=${profile.aliases.sorted().joinToString()}")
                appendLine("$profilePrefix.selections=${profile.toolIds.joinToString { it.value }}")
            }
        }
    }

    private fun cliSnapshot(tools: List<CliTool>): String = buildString {
        tools.forEachIndexed { index, tool ->
            val prefix = "cli[$index]"
            val binding = tool.binding
            appendLine("$prefix.id=${tool.id.value}")
            appendLine("$prefix.command=${binding.commandName}")
            appendLine("$prefix.groups=${binding.groups.joinToString { it.name }}")
            appendLine("$prefix.outputPolicy=${binding.outputPolicy.name}")
            appendLine("$prefix.execution=${binding.executionStatus.name}")
            appendLine("$prefix.outputOverride=${binding.outputOverride?.name.orEmpty()}")
            appendLine("$prefix.defaultOutput=${binding.defaultOutput.name}")
            appendLine("$prefix.generatedInputRequest=${binding.generatedInputRequest.orEmpty()}")
            appendLine("$prefix.products=${binding.products.joinToString { it.value }}")
            appendInputModel("$prefix.input", binding.inputModel)
        }
    }

    private fun productSnapshot(product: CliProductSpec, tools: List<CliTool>): String = buildString {
        appendLine("product=${product.id.value}")
        appendLine("productId=${product.id.value}")
        appendLine("executableName=${product.executableName}")
        appendLine("description=${product.description.compatibilityText()}")
        tools.filter { product.id in it.binding.products }.forEachIndexed { index, tool ->
            appendLine("selection[$index].id=${tool.id.value}")
            appendLine("selection[$index].command=${tool.binding.commandName}")
            appendLine("selection[$index].output=${tool.binding.outputPolicy.name}")
            appendLine("selection[$index].default=${tool.binding.defaultOutput.name}")
        }
    }

    private fun StringBuilder.appendInputModel(prefix: String, model: ToolInputModel?) {
        if (model == null) {
            appendLine("$prefix=none")
            return
        }
        model.sources.forEachIndexed { index, source ->
            appendLine("$prefix.source[$index].name=${source.name}")
            appendLine("$prefix.source[$index].kind=${source.kind.name}")
            appendLine("$prefix.source[$index].target=${source.target.compatibilityText()}")
            appendLine("$prefix.source[$index].required=${source.required}")
            appendLine("$prefix.source[$index].positional=${source.cli.positionalPathName.orEmpty()}")
            appendLine("$prefix.source[$index].path=${source.cli.pathOption.orEmpty()}")
            appendLine("$prefix.source[$index].stdin=${source.cli.stdinOption.orEmpty()}")
            appendLine("$prefix.source[$index].base64=${source.cli.base64Option.orEmpty()}")
            appendLine("$prefix.source[$index].base64Aliases=${source.cli.base64Aliases.joinToString()}")
            appendLine("$prefix.source[$index].bytes=${source.cli.bytesOption.orEmpty()}")
            appendLine("$prefix.source[$index].autoStdin=${source.cli.autoStdin}")
        }
        model.params.forEachIndexed { index, param ->
            appendLine("$prefix.param[$index].name=${param.name}")
            appendLine("$prefix.param[$index].kind=${param.kind.name}")
            appendLine("$prefix.param[$index].target=${param.targetField}")
            appendLine("$prefix.param[$index].option=${param.cliOption.orEmpty()}")
            if (param.cardinality != CliParameterCardinality.Single || param.maxOccurrences != 1) {
                appendLine("$prefix.param[$index].cardinality=${param.cardinality.name}")
                appendLine("$prefix.param[$index].maxOccurrences=${param.maxOccurrences}")
            }
        }
    }

    private fun StringBuilder.appendClass(prefix: String, spec: ClassSpec) {
        appendLine("$prefix.name=${spec.name}")
        appendLine("$prefix.kotlinFqn=${spec.kotlinFqn.orEmpty()}")
        appendLine("$prefix.oneOf=${spec.oneOf.orEmpty().joinToString()}")
        appendLine("$prefix.inputCapabilities=${spec.inputCapabilities.joinToString { it.name }}")
        appendLine("$prefix.outputCapabilities=${spec.outputCapabilities.joinToString { it.name }}")
        spec.fields.forEachIndexed { index, field -> appendField("$prefix.field[$index]", field) }
    }

    private fun StringBuilder.appendField(prefix: String, field: FieldSpec) {
        appendLine("$prefix.name=${field.name}")
        appendLine("$prefix.schemaKey=${field.schemaKey}")
        appendLine("$prefix.type=${field.type.compatibilityText()}")
        appendLine("$prefix.nullable=${field.nullable}")
        appendLine("$prefix.presence=${field.presence.compatibilityText()}")
        appendLine("$prefix.default=${field.default.compatibilityValueText()}")
        appendLine("$prefix.description=${field.describe.orEmpty().compatibilityText()}")
        appendLine("$prefix.serializer=${field.serializerFqn.orEmpty()}")
        appendLine("$prefix.minimum=${field.minimum.compatibilityValueText()}")
        appendLine("$prefix.maximum=${field.maximum.compatibilityValueText()}")
        appendLine("$prefix.maxItems=${field.maxItems.compatibilityValueText()}")
        appendLine("$prefix.maxLength=${field.maxLength.compatibilityValueText()}")
        appendLine("$prefix.itemMinimum=${field.itemMinimum.compatibilityValueText()}")
        appendLine("$prefix.itemMaximum=${field.itemMaximum.compatibilityValueText()}")
        when (val type = field.type) {
            is FieldType.ClassRef -> appendClass("$prefix.class", type.clazz)
            is FieldType.ListOf -> appendNestedType("$prefix.items", type.element)
            is FieldType.MapOf -> appendNestedType("$prefix.values", type.value)
            else -> Unit
        }
    }

    private fun StringBuilder.appendNestedType(prefix: String, type: FieldType) {
        when (type) {
            is FieldType.ClassRef -> appendClass("$prefix.class", type.clazz)
            is FieldType.ListOf -> appendNestedType("$prefix.items", type.element)
            is FieldType.MapOf -> appendNestedType("$prefix.values", type.value)
            else -> Unit
        }
    }

    private fun ToolInputPattern.compatibilityText(): String =
        if (this is ToolInputPattern.ClosedRange) "ClosedRange($parameterName)" else requireNotNull(this::class.simpleName)

    private fun SourceTargetSpec.compatibilityText(): String = when (this) {
        SourceTargetSpec.RootInput -> "root"
        is SourceTargetSpec.Field -> "field:$name"
        is SourceTargetSpec.FieldReference -> "field:${reference.name}"
    }

    private fun FieldType.compatibilityText(): String = when (this) {
        FieldType.Int32 -> "Int32"
        FieldType.Int64 -> "Int64"
        FieldType.Float64 -> "Float64"
        FieldType.UInt32 -> "UInt32"
        FieldType.ByteT -> "Byte"
        FieldType.BooleanT -> "Boolean"
        FieldType.StringT -> "String"
        FieldType.ByteArrayT -> "ByteArray"
        FieldType.JsonObjectT -> "JsonObject"
        is FieldType.ListOf -> "List<${element.compatibilityText()}>"
        is FieldType.MapOf -> "Map<${value.compatibilityText()}>"
        is FieldType.ClassRef -> "Class<${clazz.name}>"
    }

    private fun FieldPresence.compatibilityText(): String = when (this) {
        FieldPresence.Required -> "Required"
        FieldPresence.Optional -> "Optional"
        is FieldPresence.Defaulted -> "Defaulted($value)"
    }

    private fun Any?.compatibilityValueText(): String = when (this) {
        null -> ""
        is ByteArray -> contentToString()
        is SchemaIntValue.Literal -> "Literal($value)"
        SchemaIntValue.MaxInlineBinaryBase64Length -> "MaxInlineBinaryBase64Length"
        SchemaIntValue.MaxInlineBinaryBytes -> "MaxInlineBinaryBytes"
        SchemaIntValue.MaxInlineWasmBase64Length -> "MaxInlineWasmBase64Length"
        SchemaIntValue.MaxInlineWasmBytes -> "MaxInlineWasmBytes"
        else -> toString().compatibilityText()
    }

    private fun String.compatibilityText(): String = replace("\r\n", "\n").replace("\\", "\\\\").replace("\n", "\\n")

    private fun assertFingerprint(name: String, snapshot: String, expected: String) {
        val actual = snapshot.sha256()
        assertEquals(expected, actual, "$name compatibility changed; reviewed fingerprint: $actual\n${snapshot.take(12_000)}")
    }

    private fun String.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        // Reviewed: two independent changes combine here. The semantic snapshot now
        // includes field presence, so required-nullable output fields cannot silently
        // drift back to ordinary optional fields (master). On top of that,
        // `run_binary_script` gains the check/invocation surface: repeatable extra
        // inputs and script argv, baseline flags (--baselines-dir, --update-baselines),
        // --sarif-out, and the sarif output capability. All additions are additive with
        // defaults; existing inputs, outputs, and bounds are unchanged.
        // Reviewed: `run_script_suite` added as a CLI-only executable tool of the
        // hexana-cli-script product (runs .test.js suite files, reports results; not in
        // any MCP or standalone profile). Its suiteFiles input is a positional parameter,
        // and the guidance text describes the ESM-only import resolution. Combined here
        // with the field-presence snapshot extension that arrived from master.
        // Reviewed: `inspect_binary` guidance corrected — native inspection reports unreadable
        // headers and tables (not unknown record types), and a problem's `funcidx` leads to
        // `get_instructions_for_functions` rather than to `query_binary`, whose `offset` pages
        // records instead of addressing bytes. Description-only; inputs and outputs are unchanged.
        // Reviewed: `inspect_binary` is in the standalone advanced profile and the hexana-cli
        // product, but not in the IDEA toolset (whose binary-only input pattern cannot carry
        // `runtimeTargetsPath`), so the IDEA snapshot is unchanged from before the tool existed.
        // Reviewed (memory64): `FunctionMemoryWriteResult.memoryOffset` widens from Int32 to Int64 (memarg offsets
        // are u64; the JSON number for existing modules is unchanged) and the nullable `memoryIndex` output field is
        // appended (omitted for memory 0). Descriptions of existing fields and all inputs are unchanged.
        const val EXPECTED_SEMANTIC = "c8af54dcfeefae2390a32c3a5359f354cc763fb1c398719ac30e5975006b07d1"
        const val EXPECTED_IDEA = "61a577f8701b4778a5688ce89769913bbef589dce14df69aba7197a2c4a63256"
        const val EXPECTED_STANDALONE = "4844e2b72c3cf2c54e9f2824ea43e5dfc4a8001c985833a2cfe97817c96073c5"
        const val EXPECTED_MCPB = "d530ca73ea6bdcd8a8244ab0960e10c348d37932c02ff7bee2053a72760abe84"
        const val EXPECTED_MCP_PRODUCTS = "02ced32a8ad7664ddbed8b328d0b803f8b69e89f00045e7e579324f5d6161005"
        const val EXPECTED_CLI = "d56254684fce4a3cf98f3563dddfcd410c5785ddc1693f588fbe219feac0f442"
        const val EXPECTED_HEXANA_CLI = "0df0a4e2ceeb59d4e81ccb17d54504d0073a157d69f91b8c57fa01d75f71a632"
        const val EXPECTED_HEXANA_CLI_SCRIPT = "5ae8d15bdd2814e7e50481a8fee97ccc30884f02b22e3e84fe723b57f1b56b23"
    }
}
