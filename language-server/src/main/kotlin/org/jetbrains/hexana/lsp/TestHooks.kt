package org.jetbrains.hexana.lsp

/**
 * Test-only fault and delay injection, read once from [ENV]. With [ENV] unset no hook is active
 * and no hook code runs. Format, `;`-separated:
 * - `delayOpenMs=<n>`;
 * - `delayTab=<name>:<ms>` and `failTab=<name>`: a named (`table` or `group`) placeholder;
 * - `delayProviderTabs=<ms>` and `failProviderTabs`: every `provider` placeholder;
 * - `failTableRows=<title>`: the resolved tab with this title;
 * - `failStructure`: the parse gate fails with the message `test hook`. `failTab` and `failProviderTabs` use it too.
 */
class TestHooks(
    val delayOpenMs: Long = 0,
    val delayTabMs: Map<String, Long> = emptyMap(),
    val failTab: Set<String> = emptySet(),
    val failTableRows: Set<String> = emptySet(),
    val delayProviderTabsMs: Long = 0,
    val failProviderTabs: Boolean = false,
    val failStructure: Boolean = false,
) {
    /** Whether any hook is set. */
    val isActive: Boolean
        get() = delayOpenMs > 0 || delayTabMs.isNotEmpty() || failTab.isNotEmpty() || failTableRows.isNotEmpty() ||
            delayProviderTabsMs > 0 || failProviderTabs || failStructure

    companion object {
        const val ENV: String = "HEXANA_LSP_TEST_HOOKS"

        /** The message of the failures `failTab`, `failProviderTabs` and `failStructure` inject. */
        const val FAILURE_MESSAGE: String = "test hook"

        val NONE: TestHooks = TestHooks()

        /** Parses [spec] (the value of [ENV]); `null` or blank gives [NONE]. */
        fun parse(spec: String?): TestHooks {
            if (spec.isNullOrBlank()) return NONE
            var delayOpenMs = 0L
            val delayTab = LinkedHashMap<String, Long>()
            val failTab = LinkedHashSet<String>()
            val failTableRows = LinkedHashSet<String>()
            var delayProviderTabsMs = 0L
            var failProviderTabs = false
            var failStructure = false
            for (entry in spec.split(';')) {
                if (entry.isBlank()) continue
                val key = entry.substringBefore('=').trim()
                val value = entry.substringAfter('=', "")
                when (key) {
                    "delayOpenMs" -> delayOpenMs = value.trim().toLong()
                    "delayTab" -> delayTab[value.substringBeforeLast(':')] = value.substringAfterLast(':').trim().toLong()
                    "failTab" -> failTab += value
                    "failTableRows" -> failTableRows += value
                    "delayProviderTabs" -> delayProviderTabsMs = value.trim().toLong()
                    "failProviderTabs" -> failProviderTabs = true
                    "failStructure" -> failStructure = true
                    else -> System.err.println("Ignoring unknown $ENV entry: $entry")
                }
            }
            return TestHooks(delayOpenMs, delayTab, failTab, failTableRows, delayProviderTabsMs, failProviderTabs, failStructure)
        }

        fun fromEnvironment(): TestHooks = parse(System.getenv(ENV))
    }
}
