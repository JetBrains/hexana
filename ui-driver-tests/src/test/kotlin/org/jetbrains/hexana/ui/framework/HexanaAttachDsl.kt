package org.jetbrains.hexana.ui.framework

import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JListUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.tools.ide.util.common.logOutput
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A Node.js process started outside the IDE with `--inspect` on a fixed
 * loopback port, running [wasmPath] once per second. It is the most portable
 * attach target: no LLDB and no browser, only Node.js. A fixed port also
 * avoids the per-OS listening-port discovery.
 */
internal class HexanaExternalNodeProcess private constructor(
    private val process: Process,
    val port: Int,
    private val runnerDir: Path,
) : AutoCloseable {
    val pid: Long get() = process.pid()
    val isAlive: Boolean get() = process.isAlive

    override fun close() {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
        runnerDir.toFile().deleteRecursively()
    }

    companion object {
        fun start(wasmPath: Path): HexanaExternalNodeProcess {
            val node = HexanaRunConfigurationRuntimePreflight.ensureNodeJs()
            val runnerDir = Files.createTempDirectory("hexana-attach-node-")
            val runner = runnerDir.resolve("runner.mjs")
            // The module path is passed as an argument, so no quoting rules apply.
            Files.writeString(
                runner,
                """
                import { readFileSync } from "node:fs";
                const { instance } = await WebAssembly.instantiate(readFileSync(process.argv[2]));
                const add = instance.exports.add;
                let i = 0;
                setInterval(() => {
                    console.log(`tick ${'$'}{i}: ${'$'}{add ? add(i, 1) : i}`);
                    i++;
                }, 1000);
                console.log("ready");
                """.trimIndent(),
            )
            val port = freeLoopbackPort()
            val process = ProcessBuilder(node, "--inspect=127.0.0.1:$port", runner.toString(), wasmPath.toString())
                .redirectErrorStream(true)
                .redirectOutput(runnerDir.resolve("output.log").toFile())
                .start()
            val started = HexanaExternalNodeProcess(process, port, runnerDir)
            try {
                started.awaitOutput("ready", 30.seconds)
            } catch (e: Throwable) {
                started.close()
                throw e
            }
            logOutput("External Node.js pid ${started.pid}, inspector 127.0.0.1:$port, module $wasmPath")
            return started
        }

        private fun freeLoopbackPort(): Int =
            ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
    }

    private fun awaitOutput(text: String, timeout: Duration) {
        val log = runnerDir.resolve("output.log")
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val output = if (Files.exists(log)) Files.readString(log) else ""
            if (text in output) return
            check(process.isAlive) { "Node.js exited with ${process.exitValue()} before '$text': $output" }
            Thread.sleep(200)
        }
        error("Node.js printed no '$text' within $timeout: ${Files.readString(log)}")
    }
}

/**
 * Attaches to [pid] through **Run | Attach to Process…**, choosing the
 * debugger whose name contains [debuggerNamePrefix].
 *
 * - IDE 2026.2+ shows a dialog: a process table (with a pid column) and a
 *   default "Attach with <debugger>" button for the selected row. The helper
 *   filters the table to [pid] and presses the button, which must name
 *   Hexana's debugger.
 * - Earlier IDEs show a list popup with the pid in each row. With several
 *   debuggers for one process (the bundled JavaScript debugger also offers
 *   Node.js inspectors) the row opens a submenu of debuggers; with one,
 *   clicking the row attaches.
 *
 * With [inspectorPort], the dialog row is also found by `127.0.0.1:<port>` in
 * its command line. The pid of the started process is not always the pid of
 * the process that listens: a launcher wrapper on PATH (`node.cmd`, a shell
 * shim) starts the real runtime as its child.
 */
internal fun HexanaIde.attachToProcess(
    pid: Long,
    debuggerNamePrefix: String = "Hexana WebAssembly",
    timeout: Duration = 1.minutes,
    inspectorPort: Int? = null,
) {
    val target = AttachTarget(pid, inspectorPort)
    invokeAttachToProcess()
    val pidWord = Regex("""(^|\D)$pid(\D|$)""")
    driver.withContext {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        var nextInvocation = System.nanoTime() + ATTACH_DIALOG_WAIT.inWholeNanoseconds
        // What the last poll saw, for the timeout message: the lookups below swallow
        // remote-call failures, so without this a timeout says nothing about the cause.
        var lastSeen = "nothing polled yet"
        var lastError: Throwable? = null
        while (System.nanoTime() < deadline) {
            val tables = ui.xx(JTableUiComponent::class.java) { byType(javax.swing.JTable::class.java) }.list()
            val tableNumbers = mutableListOf<List<String>>()
            val table = tables.firstOrNull { table ->
                runCatching {
                    val content = table.content()
                    tableNumbers += content.values.flatMap { it.values }.map(String::trim)
                        .filter { cell -> cell.isNotEmpty() && cell.all(Char::isDigit) }.take(40)
                    target.rowIn(content) != null
                }.onFailure { lastError = it }.getOrDefault(false)
            }
            if (table != null) {
                attachFromDialog(table, target, debuggerNamePrefix)
                return@withContext
            }
            val lists = ui.xx(JListUiComponent::class.java) { byType(javax.swing.JList::class.java) }.list()
            val list = lists.firstOrNull { list ->
                runCatching { list.items.any(pidWord::containsMatchIn) }.onFailure { lastError = it }.getOrDefault(false)
            }
            if (list != null) {
                attachFromPopup(list, pidWord, debuggerNamePrefix)
                return@withContext
            }
            lastSeen = "${tables.size} table(s) with numeric cells $tableNumbers, ${lists.size} list(s)"
            // Neither the dialog nor the popup showed up: the invocation was lost (see invokeAttachToProcess).
            if (tables.isEmpty() && lists.isEmpty() && System.nanoTime() > nextInvocation) {
                logOutput("Attach to Process showed nothing within $ATTACH_DIALOG_WAIT; invoking it again")
                invokeAttachToProcess()
                nextInvocation = System.nanoTime() + ATTACH_DIALOG_WAIT.inWholeNanoseconds
            }
            Thread.sleep(500)
        }
        throw AssertionError(
            "Timed out waiting for Attach to Process to list $target; last poll saw $lastSeen",
            lastError,
        )
    }
}

private val ATTACH_DIALOG_WAIT = 15.seconds

/** The process to attach to: its [pid], or the command line that names its inspector [port]. */
private class AttachTarget(val pid: Long, val port: Int?) {
    private val inspectorAddress = port?.let { "127.0.0.1:$it" }

    /**
     * The row of the process in `content[row][column]`. The command line naming the inspector wins, because
     * only the listening process has Hexana's debugger; a listed wrapper names it too, and the pid breaks
     * that tie. Without such a row, the row with the pid.
     */
    fun rowIn(content: Map<Int, Map<Int, String>>): Int? {
        val pidRows = rowsWith(content) { it.trim() == "$pid" }
        val inspectorRows = inspectorAddress?.let { address -> rowsWith(content) { address in it } }.orEmpty()
        return inspectorRows.singleOrNull()
            ?: inspectorRows.intersect(pidRows).singleOrNull()
            ?: pidRows.singleOrNull()
    }

    private fun rowsWith(content: Map<Int, Map<Int, String>>, match: (String) -> Boolean): Set<Int> =
        content.filterValues { row -> row.values.any(match) }.keys

    override fun toString(): String = "process $pid" + (inspectorAddress?.let { " (inspector $it)" } ?: "")
}

/**
 * Invokes **Run | Attach to Process…** with the IDE frame as its data context.
 *
 * Without a component, the action takes its context from the focus owner. When the IDE is not
 * the active application (seen on the macOS CI agents: Finder in the menu bar, the Hexana
 * What's New page in the editor), there is none, the context has no project, and the action
 * silently does nothing. The frame is also brought to front, best-effort, because the dialog
 * is then driven by keyboard.
 */
private fun HexanaIde.invokeAttachToProcess() {
    val frame = driver.ideFrame()
    runCatching { frame.toFront() }.onFailure { logOutput("Could not bring the IDE frame to front: $it") }
    driver.invokeAction("XDebugger.AttachToProcess", now = false, component = frame.component)
}

/**
 * Remote Swing calls only, no Robot input: mouse clicks in this modal dialog
 * lose their release event on macOS, and keystrokes go to whichever
 * application is active, which on the macOS CI agents is not always the IDE
 * (Finder in the menu bar: the search stayed empty and Enter was lost).
 *
 * The dialog refreshes its process list, which can reset the selection, so
 * the helper re-selects the row through Swing until both hold: the row is
 * selected and the default "Attach with <debugger>" button names Hexana's
 * debugger. Then it presses that button with `doClick()` on the EDT. When
 * another debugger is the default, it runs Hexana's entry of the button's
 * dropdown instead.
 */
private fun com.intellij.driver.client.Driver.attachFromDialog(
    table: JTableUiComponent,
    target: AttachTarget,
    debuggerNamePrefix: String,
    timeout: Duration = 30.seconds,
) {
    val buttonText = "Attach with $debuggerNamePrefix"
    val deadline = System.nanoTime() + timeout.inWholeNanoseconds
    var selectedValue: String? = null
    var attachButtons: List<String> = emptyList()
    var attachOptionNames: List<String> = emptyList()
    while (System.nanoTime() < deadline) {
        val pidRow = runCatching { target.rowIn(table.content()) }.getOrNull()
        val selected = runCatching { table.getSelectedRow() }.getOrDefault(-1)
        selectedValue = runCatching { table.selectionValue() }.getOrNull()
        if (pidRow != null && pidRow != selected) {
            logOutput("Attach to Process dialog: selecting row $pidRow for $target (selected: $selected)")
            runCatching { cast(table.component, AttachProcessTable::class).setRowSelectionInterval(pidRow, pidRow) }
        } else if (pidRow != null) {
            attachButtons = ui.xx { contains(byVisibleText("Attach with")) }.list()
                .map { button -> runCatching { button.getAllTexts().joinToString(" ") { it.text } }.getOrDefault("") }
            val button = if (attachButtons.any { buttonText in it }) attachButton(buttonText) else null
            if (button != null) {
                logOutput("Attach to Process dialog: pressing '$buttonText' for $target")
                withContext(OnDispatcher.EDT) { button.doClick() }
                return
            }
            // Several debuggers for the process (CLion: the native ones too): the default button names
            // another one, and Hexana's is in the button's dropdown.
            val options = attachOptions()
            attachOptionNames = options.map { it.first }
            val option = options.firstOrNull { (name, _) -> debuggerNamePrefix in name }
            if (option != null) {
                logOutput("Attach to Process dialog: choosing '${option.first}' from the attach button options for $target")
                withContext(OnDispatcher.EDT) { option.second.actionPerformed(null) }
                return
            }
        }
        Thread.sleep(250)
    }
    throw AssertionError(
        "Attach to Process dialog never offered '$buttonText' for $target within $timeout; " +
            "selected row: $selectedValue, attach buttons: $attachButtons, button options: $attachOptionNames",
    )
}

/** The dialog's attach button whose text contains [text]: the default button for the selected process. */
private fun com.intellij.driver.client.Driver.attachButton(text: String): AbstractButtonRef? =
    ui.xx { byType(javax.swing.JButton::class.java) }.list()
        .mapNotNull { runCatching { cast(it.component, AbstractButtonRef::class) }.getOrNull() }
        .firstOrNull { button -> runCatching { text in button.getText().orEmpty() }.getOrDefault(false) }

@Remote("javax.swing.AbstractButton")
private interface AbstractButtonRef {
    fun getText(): String?
    fun doClick()
}

/**
 * The debuggers in the dropdown of the dialog's attach button (a `JBOptionButton`) with their actions.
 * Running an option attaches with that debugger and closes the dialog, like choosing it in the dropdown,
 * without a Robot click: those are lost in this dialog on macOS. Empty with a single debugger.
 */
private fun com.intellij.driver.client.Driver.attachOptions(): List<Pair<String, SwingActionRef>> =
    ui.xx { byClass("JBOptionButton") }.list().flatMap { button ->
        runCatching {
            cast(button.component, OptionButtonRef::class).getOptions().orEmpty().map { action ->
                (action.getValue(javax.swing.Action.NAME).orEmpty()) to action
            }
        }.getOrDefault(emptyList())
    }

@Remote("com.intellij.ui.components.JBOptionButton", plugin = "org.jetbrains.hexana")
private interface OptionButtonRef {
    fun getOptions(): Array<SwingActionRef>?
}

@Remote("javax.swing.Action")
private interface SwingActionRef {
    fun getValue(key: String): String?
    fun actionPerformed(e: java.awt.event.ActionEvent?)
}

@Remote("javax.swing.JTable")
private interface AttachProcessTable {
    fun setRowSelectionInterval(index0: Int, index1: Int)
}

private fun com.intellij.driver.client.Driver.attachFromPopup(
    processes: JListUiComponent,
    pidWord: Regex,
    debuggerNamePrefix: String,
) {
    val items = processes.items
    logOutput("Attach to Process items: $items")
    processes.clickItemAtIndex(items.indexOfFirst(pidWord::containsMatchIn))
    val debuggers = try {
        awaitList("a debugger submenu", 5.seconds) { list -> list.any { debuggerNamePrefix in it } }
    } catch (_: AssertionError) {
        null
    }
    if (debuggers != null) {
        logOutput("Debuggers: ${debuggers.items}")
        debuggers.clickItemAtIndex(debuggers.items.indexOfFirst { debuggerNamePrefix in it })
    }
}

/** Waits until an attached Hexana CDP session runs, failing with the last state otherwise. */
internal fun HexanaIde.awaitAttachedWasmSession(timeout: Duration = 1.minutes): HexanaWasmDebuggerTabState {
    val deadline = System.nanoTime() + timeout.inWholeNanoseconds
    var last: HexanaWasmDebuggerTabState? = null
    while (System.nanoTime() < deadline) {
        last = driver.wasmDebuggerTabState()
        if (last.sessionActive) return last
        Thread.sleep(500)
    }
    throw AssertionError("No Hexana debug session started after attaching; last state: $last")
}

/** Stops the current debug session the way the toolbar's Stop does. */
internal fun HexanaIde.stopAttachedSession() {
    driver.stopWasmDebugSession()
}

private fun com.intellij.driver.client.Driver.awaitList(
    description: String,
    timeout: Duration,
    predicate: (List<String>) -> Boolean,
): JListUiComponent {
    val deadline = System.nanoTime() + timeout.inWholeNanoseconds
    while (System.nanoTime() < deadline) {
        val match = ui.xx(JListUiComponent::class.java) { byType(javax.swing.JList::class.java) }.list()
            .firstOrNull { list -> runCatching { predicate(list.items) }.getOrDefault(false) }
        if (match != null) return match
        Thread.sleep(500)
    }
    throw AssertionError("Timed out waiting for $description")
}
