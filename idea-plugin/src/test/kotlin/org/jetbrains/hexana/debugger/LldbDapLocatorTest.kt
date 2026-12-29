package org.jetbrains.hexana.debugger

import com.intellij.execution.ExecutionException
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.debugger.local.LldbDapLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTime

class LldbDapLocatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val root: Path get() = temp.root.toPath()
    private var onPath: Path? = null
    private var developerFolder: Path? = null

    @Before
    fun notOnWindows() = assumeFalse("Not offered on Windows", SystemInfo.isWindows)

    private fun executable(path: String, content: String = ""): Path {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
        file.toFile().setExecutable(true)
        return file
    }

    private fun locator(isMac: Boolean) = LldbDapLocator(
        isMac,
        root,
        { name ->
            assertEquals("lldb-dap", name)
            onPath
        },
        { developerFolder },
    )

    private fun find(isMac: Boolean, override: String = ""): Path = locator(isMac).find(override)

    private fun error(isMac: Boolean, override: String = ""): String? =
        assertThrows(ExecutionException::class.java) { find(isMac, override) }.message

    /** Finds each of [places], given best first: adds them from the last to the first, and each new one must win. */
    private fun assertOrder(isMac: Boolean, places: List<String>) {
        for (place in places.reversed()) {
            val file = executable(place)
            assertEquals(file, find(isMac))
        }
    }

    @Test
    fun orderOnMac() {
        developerFolder = root.resolve("Xcode/Developer")
        assertOrder(
            isMac = true,
            listOf(
                "Xcode/Developer/usr/bin/lldb-dap",
                "Library/Developer/CommandLineTools/usr/bin/lldb-dap",
                "opt/homebrew/opt/lldb/bin/lldb-dap",
                "opt/homebrew/opt/llvm/bin/lldb-dap",
                "usr/local/opt/lldb/bin/lldb-dap",
                "usr/local/opt/llvm/bin/lldb-dap",
            ),
        )
        assertPathAndOverrideFirst(isMac = true)
    }

    @Test
    fun orderOnLinux() {
        assertOrder(
            isMac = false,
            listOf(
                "usr/bin/lldb-dap-19",
                "usr/bin/lldb-dap-9",
                "usr/lib/llvm-20/bin/lldb-dap",
                "usr/lib/llvm-19/bin/lldb-dap",
                "usr/lib/llvm-9/bin/lldb-dap",
            ),
        )
        assertPathAndOverrideFirst(isMac = false)
    }

    private fun assertPathAndOverrideFirst(isMac: Boolean) {
        val path = executable("path/lldb-dap")
        onPath = path
        assertEquals(path, find(isMac))
        val override = executable("own/my-lldb-dap")
        assertEquals(override, find(isMac, override.toString()))
    }

    @Test
    fun ignoresFilesThatAreNotExecutable() {
        for ((isMac, bad, good) in listOf(
            Triple(true, "Library/Developer/CommandLineTools/usr/bin/lldb-dap", "opt/homebrew/opt/lldb/bin/lldb-dap"),
            Triple(false, "usr/bin/lldb-dap-20", "usr/bin/lldb-dap-19"),
        )) {
            executable(bad).toFile().setExecutable(false)
            val file = executable(good)
            assertEquals(file, find(isMac))
        }
    }

    @Test
    fun ignoresFolders() {
        Files.createDirectories(root.resolve("usr/bin/lldb-dap-20"))
        val file = executable("usr/bin/lldb-dap-19")
        assertEquals(file, find(isMac = false))
    }

    @Test
    fun wrongOverrideIsAnErrorWithoutFallback() {
        onPath = executable("path/lldb-dap")
        val missing = root.resolve("missing").toString()
        val text = executable("text").also { it.toFile().setExecutable(false) }.toString()
        val folder = temp.newFolder("folder").path
        for (isMac in listOf(true, false)) for (override in listOf(missing, text, folder)) {
            assertEquals(
                "The registry key hexana.native.debugger.lldbDap names $override, which is not an executable file.",
                error(isMac, override),
            )
        }
    }

    @Test
    fun nothingFound() {
        assertEquals(
            "Debugging needs lldb-dap. Install Xcode or its Command Line Tools with `xcode-select --install`, " +
                "or set the path in the registry key hexana.native.debugger.lldbDap.",
            error(isMac = true),
        )
        assertEquals(
            "Debugging needs lldb-dap. Install the package lldb of your distribution, " +
                "or set the path in the registry key hexana.native.debugger.lldbDap.",
            error(isMac = false),
        )
    }

    /** Each system has its own places. */
    @Test
    fun doesNotMixTheSystems() {
        executable("usr/bin/lldb-dap-19")
        error(isMac = true)
        executable("opt/homebrew/opt/lldb/bin/lldb-dap")
        assertEquals(root.resolve("usr/bin/lldb-dap-19"), find(isMac = false))
        Files.delete(root.resolve("usr/bin/lldb-dap-19"))
        error(isMac = false)
    }

    @Test
    fun developerFolderComesFromXcodeSelect() {
        val works = executable("works", "#!/bin/sh\n[ \"$1\" = -p ] && echo /Some/Xcode.app/Developer\n")
        assertEquals(Path.of("/Some/Xcode.app/Developer"), developerFolderOf(works))
    }

    @Test
    fun failingXcodeSelectMeansNone() {
        val fails = executable("fails", "#!/bin/sh\necho /Some/Folder\nexit 2\n")
        assertNull(developerFolderOf(fails))
        assertNull(developerFolderOf(executable("silent", "#!/bin/sh\n")))
        assertNull(developerFolderOf(root.resolve("missing")))
    }

    /** The constructor without a modality needs an application. */
    private fun progress() = EmptyProgressIndicator(ModalityState.nonModal())

    private fun developerFolderOf(xcodeSelect: Path): Path? = LldbDapLocator.developerFolder(xcodeSelect, progress())

    /**
     * Prints a folder and then does not end for a long time, so that a result other than `null` shows that nothing stopped
     * it. `exec`: the script must not leave a child behind when it is killed.
     */
    private fun hangingXcodeSelect(): Path = executable("hangs", "#!/bin/sh\necho /Some/Folder\nexec sleep 600\n")

    @Test
    fun cancelStopsHangingXcodeSelect() {
        val hangs = hangingXcodeSelect()
        val cancelAt = System.nanoTime() + 500.milliseconds.inWholeNanoseconds
        // Not cancel(): that needs an application too.
        val indicator = object : ProgressIndicator by progress() {
            override fun isCanceled(): Boolean = System.nanoTime() >= cancelAt

            override fun checkCanceled() {
                if (isCanceled) throw ProcessCanceledException()
            }
        }
        val time = measureTime {
            // A time limit that is longer than the script runs: only Cancel can end the wait early.
            assertThrows(ProcessCanceledException::class.java) {
                LldbDapLocator.developerFolder(hangs, indicator, 1.hours.inWholeMilliseconds)
            }
        }
        // Far more than it takes, also on a loaded computer, and far less than the script runs.
        assertTrue("Cancel took $time", time < 5.minutes)
    }

    @Test
    fun hangingXcodeSelectIsGivenUpAfterTheTimeLimit() {
        assertNull(LldbDapLocator.developerFolder(hangingXcodeSelect(), progress(), 500))
    }
}
