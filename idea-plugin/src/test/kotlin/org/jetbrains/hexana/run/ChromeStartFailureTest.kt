package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/** A browser session that cannot start leaves no browser, no HTTP server and no profile folder behind. */
class ChromeStartFailureTest : DebugStartTestCase() {

    fun testChromeThatExits() {
        if (SystemInfo.isWindows) return
        assertNothingIsLeft(fakeProgram("chrome", then = "exit 3"), "Chrome process terminated before debug server started")
    }

    fun testChromeWithoutAPage() {
        if (SystemInfo.isWindows) return
        // It lists one target, which is not a page.
        FakeCdpTarget { _, _ -> emptyMap() }.use {
            val chrome = fakeProgram("chrome", "DevTools listening on ws://127.0.0.1:${it.port}/devtools/browser/1")
            assertNothingIsLeft(chrome, "Failed to discover Chrome page debug target")
        }
    }

    fun testCancel() {
        if (SystemInfo.isWindows) return
        val chrome = fakeProgram("chrome")
        assertCancelEnds(chrome) { debug(configuration(WasmEngine.BROWSER, "c-dwarf5-O0", chrome)) }
        assertServerAndProfileAreGone(chrome)
    }

    private fun assertNothingIsLeft(chrome: FakeProgram, reason: String) {
        val failure = runCatching { debug(configuration(WasmEngine.BROWSER, "c-dwarf5-O0", chrome)) }.exceptionOrNull()
        assertTrue("the original error is passed on: $failure", failure is ExecutionException && reason in failure.message.orEmpty())
        waitFor("Chrome is dead", seconds = 10) { !chrome.isAlive }
        assertServerAndProfileAreGone(chrome)
    }

    private fun assertServerAndProfileAreGone(chrome: FakeProgram) {
        val page = URI(chrome.arguments.last())
        waitFor("the HTTP server at $page is stopped", seconds = 10) { !accepts(page.port) }
        val profile = File(chrome.arguments.single { it.startsWith(PROFILE) }.removePrefix(PROFILE))
        waitFor("the profile folder $profile is deleted", seconds = 10) { !profile.exists() }
    }

    private fun accepts(port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_000) } }.isSuccess

    private companion object {
        const val PROFILE = "--user-data-dir="
    }
}
