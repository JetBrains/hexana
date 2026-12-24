package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderKind
import org.jetbrains.hexana.providers.createBinaryProvider
import org.jetbrains.hexana.shared.TableTabsProvider
import org.jetbrains.hexana.shared.TableTabsProviderRegistry

/**
 * Windows-style idle release: after [quietMillis] with no request in flight and none arriving, a
 * session closes its mapping and remaps on the next request.
 */
class IdleReleasePolicy(val enabled: Boolean, val quietMillis: Long) {
    companion object {
        const val WINDOWS_IDLE_RELEASE_MS: Long = 5_000

        val DISABLED: IdleReleasePolicy = IdleReleasePolicy(enabled = false, quietMillis = WINDOWS_IDLE_RELEASE_MS)

        /** On on Windows, off elsewhere. */
        fun platformDefault(): IdleReleasePolicy = IdleReleasePolicy(
            enabled = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
            quietMillis = WINDOWS_IDLE_RELEASE_MS,
        )
    }
}

/** Builds a provider for a resolved kind; the default is the shared factory the IntelliJ editor uses. */
fun interface ProviderFactory {
    fun create(
        kind: BinaryProviderKind,
        head: CommonByteBuffer,
        path: String,
        fileSize: Long,
        source: LargeBytes,
    ): BinaryProvider

    companion object {
        val DEFAULT: ProviderFactory = ProviderFactory { kind, head, path, fileSize, source ->
            createBinaryProvider(kind, head, path, fileSize, source)
        }
    }
}

/**
 * Server construction parameters. Every field except the defaults is a test seam.
 *
 * @param tabProviders the table tab providers, in registry order
 * @param checkFileOnEachRequest the `stat` (size, mtime) check at the start of every document request;
 *   tests turn it off to reach the mapped-memory fault path
 * @param isProcessAlive whether the `initialize` `processId` is still running
 * @param parentPollMillis how often [isProcessAlive] is polled
 * @param onMappingReleased runs on the thread that releases a file mapping, as part of the release; tests make a
 *   release slow with it
 */
class ServerConfig(
    val tabProviders: List<TableTabsProvider> = TableTabsProviderRegistry.providers,
    val providerFactory: ProviderFactory = ProviderFactory.DEFAULT,
    val idleRelease: IdleReleasePolicy = IdleReleasePolicy.platformDefault(),
    val testHooks: TestHooks = TestHooks.fromEnvironment(),
    val checkFileOnEachRequest: Boolean = true,
    val isProcessAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    val parentPollMillis: Long = 1_000,
    val onMappingReleased: () -> Unit = {},
)
