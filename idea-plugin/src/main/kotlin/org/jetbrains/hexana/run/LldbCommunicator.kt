package org.jetbrains.hexana.run

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Key
import org.jetbrains.hexana.shared.LldbStopEvent
import org.jetbrains.hexana.shared.parseLldbStopEvent
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Manages communication with an LLDB process.
 *
 * Commands are sent via the process's stdin. Output is received through
 * an [OSProcessHandler] listener (so the handler's built-in stream
 * reading is not bypassed). The communicator parses output lines
 * looking for stop events (breakpoint hits, step completions, process
 * exit) and makes them available via [waitForStopEvent].
 */
/**
 * Outcome of `breakpoint set --address`, see [addressBreakpointOutcome]: the
 * LLDB breakpoint id if there is one, whether all its locations are resolved,
 * and an error when LLDB rejected the command, could not set the breakpoint or
 * did not answer in time. An [error] with a [breakpointId] leaves a breakpoint
 * in LLDB that the caller has to delete.
 *
 * [notSent] is true when nothing was written, because the program runs and the
 * caller asked for a change of a stopped program only.
 */
data class AddressBreakpointOutcome(
    val breakpointId: Int?,
    val resolved: Boolean,
    val error: String?,
    val notSent: Boolean = false,
)

class LldbCommunicator(private val processHandler: OSProcessHandler) {

    private val writer: BufferedWriter =
        BufferedWriter(OutputStreamWriter(processHandler.process.outputStream))

    private val stopEvents = LinkedBlockingQueue<StopEvent>()

    /**
     * Lock protecting command-response collection state.
     * When a caller uses [sendCommandAndCollectOutput], incoming output
     * lines between the start and end fence markers are captured here.
     */
    private val responseLock = Any()

    /**
     * Serializes [sendCommandAndCollectOutput] and [sendPythonScriptAndCollectOutput]
     * so that only one collect-output command is in-flight at a time.
     *
     * Reentrant because several helpers (e.g. [sendBreakpointAndCheckResolved])
     * delegate to [sendCommandAndCollectOutput] and may themselves be called from a context that already holds the lock.
     * (In practice today's callers do not nest, but the reentrant policy avoids
     * a deadlock if they ever do.)
     */
    private val commandLock = ReentrantLock()
    private var responseCollector: MutableList<String>? = null
    private var responseLatch: CountDownLatch? = null
    private var responseEndMarker: String? = null

    /** The question of [ask] whose plain output LLDB is printing now. Guarded by [responseLock]. */
    private var plainQuestion: OpenQuestion? = null

    /** Whether LLDB has Python, see [hasPython]. */
    private val python = CompletableFuture<Boolean>()
    private val isPythonProbeSent = AtomicBoolean()

    /**
     * When `true`, stop-event parsing is suppressed so that output
     * from informational commands (like `bt`, `frame info`, `frame variable`)
     * is not mistaken for a real process stop. Without this guard,
     * a `bt` response that contains `stop reason = breakpoint 1.1`
     * would feed a spurious [StopEvent] into the queue and cause
     * the event loop to trigger [WasmDebugProcess.handleStop] again,
     * which in turn issues another `bt` — creating an infinite loop.
     */
    @Volatile
    @PublishedApi
    internal var suppressStopEvents = false

    /**
     * Held while a command is written, so that no command can slip in between setting [isRunning] and writing the
     * command that resumes the program. Never held while waiting for LLDB, and never taken by the output listener.
     */
    private val runStateLock = Any()

    /** `true` from a command that resumes the program until a stop is accepted into the queue. */
    @Volatile
    var isRunning = false
        private set

    /** `true` if the program was last resumed by a step, `false` if it was by [resume] or [runProcess]. */
    @Volatile
    var lastRunCommandWasStep = false
        private set

    /** A breakpoint change while the program runs. LLDB repeats [marker] when it has carried out the change. */
    private class ChangeWhileRunning {
        val marker: String = "__HEXANA_CHANGED_${UUID.randomUUID()}__"

        @Volatile
        var finishedAtNanos: Long? = null
    }

    /** The last change since the last run command. Written under [runStateLock]. */
    @Volatile
    private var changeWhileRunning: ChangeWhileRunning? = null

    /** Since the last run command, [pause] was called. Guarded by [runStateLock]. */
    private var pauseRequested = false

    /** `true` if LLDB gave `signal SIGTRAP` as the reason of the last accepted stop. */
    @Volatile
    private var lastStopWasSigtrap = false

    @Volatile
    private var lastStopAtNanos = 0L

    private class OpenQuestion(val question: LldbQuestion, val onAnswer: (LldbAnswer) -> Unit) {
        val id: String = UUID.randomUUID().toString()

        /** The name of the breakpoint in an LLDB without Python. LLDB allows no `-` in it. */
        val plainName: String = "hexana_" + id.replace('-', '_')

        /** What LLDB printed between the markers of a plain question. Guarded by [responseLock]. */
        val plainOutput = ArrayList<String>()

        /** Completed with `null` if the process ended without an answer. */
        val answer = CompletableFuture<LldbAnswer?>()
    }

    /** Questions of [ask] without an answer, by id. A question stays here after its timeout. */
    private val openQuestions = ConcurrentHashMap<String, OpenQuestion>()

    /** Guarded by [runStateLock]. */
    private var questionCodeInstalled = false

    /** Set before [openQuestions] is emptied for the last time, so that no later question waits for a dead process. */
    @Volatile
    private var isLldbTerminated = false

    /** `true` once the program or LLDB itself has ended. */
    val hasEnded: Boolean
        get() = debuggeeExited || isLldbTerminated

    /**
     * Set to `true` once [destroy] has been called. Commands sent
     * after this point are silently dropped — the stream is expected
     * to be (or become) closed, so IOExceptions are not logged as
     * warnings.
     */
    @Volatile
    private var destroyed = false

    /**
     * Set to `true` when the debuggee process has exited (LLDB
     * reports `Process exited`).  Commands sent after this point
     * are silently dropped to avoid "Process is not running"
     * errors — particularly on Windows where the debuggee can
     * exit between a stop event being queued and the event loop
     * sending a `continue`.
     */
    @Volatile
    var debuggeeExited = false
        private set

    /**
     * Gets the id of a breakpoint for which LLDB prints that it has found a location later. Runs on LLDB's output thread, so
     * it must hand the work to another one.
     */
    @Volatile
    internal var onLocationAdded: (breakpointId: Int) -> Unit = {}

    /**
     * Installs a [ProcessAdapter] on the handler that parses every
     * output line for stop-event patterns. Call this before starting
     * the process handler.
     */
    fun attachToProcessHandler() {
        processHandler.addProcessListener(object : ProcessAdapter() {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val text = event.text ?: return
                for (line in text.lines()) {
                    if (line.isBlank()) continue
                    LOG.debug("LLDB> $line")
                    if (ANSWER_TAG in line) {
                        acceptAnswer(line)
                        continue
                    }
                    if (PYTHON_PROBE in line) {
                        acceptPythonProbe(line)
                        continue
                    }
                    if (CHANGE_TAG in line) {
                        changeWhileRunning?.let { if ("'${it.marker}'" in line) it.finishedAtNanos = System.nanoTime() }
                        continue
                    }
                    val plainMarker = PLAIN_MARKER_REGEX.find(line)
                    if (plainMarker != null) {
                        acceptPlainMarker(isStart = plainMarker.groupValues[1] == PLAIN_START, id = plainMarker.groupValues[2])
                        continue
                    }
                    LOCATION_ADDED.find(line)?.let { onLocationAdded(it.groupValues[1].toInt()) }
                    var insideResponse = false
                    synchronized(responseLock) {
                        val endMarker = responseEndMarker
                        val question = plainQuestion
                        if (question != null) {
                            // LLDB runs one command after the other, so this belongs to no other command.
                            question.plainOutput += line
                        } else if (endMarker != null) {
                            insideResponse = true
                            if (line.trim() == endMarker || "'$endMarker'" in line) {
                                responseEndMarker = null
                                responseLatch?.countDown()
                            } else if (!line.trimStart().startsWith(LLDB_PROMPT_PREFIX)) {
                                // Skip LLDB command echoes (e.g. "(lldb) expression -- x")
                                // so they don't leak into collected output.
                                responseCollector?.add(line)
                            }
                        }
                    }
                    // Skip stop-event detection for lines that are part
                    // of a command response or while suppression is active.
                    // Without this guard, `bt` or `frame info` output that
                    // echoes "stop reason = breakpoint" would be
                    // misinterpreted as a new process stop.
                    //
                    // ProcessExited events are NEVER suppressed and NEVER
                    // blocked by insideResponse: if the debuggee exits
                    // while a command response is being collected or while
                    // stop events are suppressed (e.g. during
                    // handleStopImpl → resumePastTrap), the exit event
                    // must still be queued so the event loop can terminate
                    // the debug session. Without this, the "Process exited"
                    // line gets swallowed into the response collector and
                    // the session hangs forever.
                    if (!insideResponse && !suppressStopEvents) {
                        val stopEvent = parseStopEvent(line)
                        if (stopEvent != null) {
                            LOG.debug("LLDB stop-event parsed (normal path): $stopEvent")
                            acceptStopEvent(stopEvent, line)
                        }
                    } else {
                        // Even when inside a response or suppressed, always
                        // parse and queue process-exit events to prevent the
                        // event loop from spinning forever after the debuggee
                        // exits.
                        val stopEvent = parseStopEvent(line)
                        if (stopEvent is StopEvent.ProcessExited) {
                            LOG.debug("LLDB stop-event parsed (insideResponse=$insideResponse, suppressStopEvents=$suppressStopEvents): $stopEvent")
                            acceptStopEvent(stopEvent)
                        } else if (stopEvent != null) {
                            LOG.debug("LLDB stop-event DROPPED (insideResponse=$insideResponse, suppressStopEvents=$suppressStopEvents): $stopEvent")
                        }
                    }
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                LOG.debug("LLDB processTerminated callback: exitCode=${event.exitCode}, debuggeeExited=$debuggeeExited")
                isRunning = false
                stopEvents.offer(StopEvent.ProcessExited(event.exitCode))
                isLldbTerminated = true
                python.complete(false)
                for (id in openQuestions.keys) openQuestions.remove(id)?.answer?.complete(null)
            }
        })
    }

    /** Passes the answer in [line] to its question. Runs on LLDB's output thread. */
    private fun acceptAnswer(line: String) {
        val (id, json) = ANSWER_REGEX.find(line)?.destructured ?: run {
            LOG.warn("Ignoring a damaged LLDB answer: $line")
            return
        }
        val answer = parseLldbAnswer(json) ?: run {
            LOG.warn("Ignoring a damaged LLDB answer: $line")
            return
        }
        completeQuestion(id, answer)
    }

    private fun completeQuestion(id: String, answer: LldbAnswer) {
        val question = openQuestions.remove(id) ?: run {
            LOG.warn("Ignoring an LLDB answer without an open question: $id $answer")
            return
        }
        try {
            question.onAnswer(answer)
        } catch (e: Exception) {
            LOG.warn("Failed to record an LLDB answer: $answer", e)
        }
        question.answer.complete(answer)
    }

    /** Starts or ends reading the output of a plain question. Runs on LLDB's output thread. */
    private fun acceptPlainMarker(isStart: Boolean, id: String) {
        val finished = synchronized(responseLock) {
            val current = plainQuestion
            plainQuestion = if (isStart) openQuestions[id] else null
            current?.takeIf { !isStart && it.id == id }
        } ?: return
        // Nobody adds lines any more.
        completeQuestion(id, parsePlainAnswer(finished.question, finished.plainName, finished.plainOutput))
    }

    /** Python prints the probe alone in a line. `apropos` runs after it and prints the probe in quotes, with or without Python. */
    private fun acceptPythonProbe(line: String) {
        if (line.trim() == PYTHON_PROBE) python.complete(true)
        if ("'$PYTHON_PROBE'" in line && python.complete(false)) LOG.info("LLDB has no Python, using plain commands")
    }

    /**
     * Whether LLDB was built with Python and can use it, for example not in the wasi-sdk. The first call asks LLDB; later
     * calls know the answer.
     *
     * @return `null` if LLDB did not answer within [timeoutMs].
     */
    internal fun hasPython(timeoutMs: Long): Boolean? {
        if (isPythonProbeSent.compareAndSet(false, true)) {
            synchronized(runStateLock) {
                // The import tells Python from Lua.
                sendCommand("script import base64; print(\"$PYTHON_PROBE\")")
                sendCommand("apropos $PYTHON_PROBE")
            }
        }
        return try {
            python.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        }
    }

    /** Queues [event], read from [line]. The program counts as stopped before a reader of the queue can see the event. */
    private fun acceptStopEvent(event: StopEvent, line: String? = null) {
        lastStopWasSigtrap = line != null && SIGTRAP_STOP in line
        lastStopAtNanos = System.nanoTime()
        isRunning = false
        if (event is StopEvent.ProcessExited) {
            debuggeeExited = true
            LOG.debug("Debuggee process exited (code=${event.exitCode}), will drop further commands")
        }
        stopEvents.offer(event)
    }

    /**
     * Sends a command to LLDB via stdin.
     */
    fun sendCommand(command: String) {
        if (destroyed) {
            LOG.debug("LLDB CMD (dropped, already destroyed): $command")
            return
        }
        if (debuggeeExited) {
            LOG.debug("LLDB CMD (dropped, debuggee exited): $command")
            return
        }
        LOG.debug("LLDB CMD: $command")
        try {
            synchronized(runStateLock) {
                if (destroyed) return
                writer.write(command)
                writer.newLine()
                writer.flush()
            }
        } catch (e: java.io.IOException) {
            if (destroyed) {
                // Expected during shutdown — the process stream is closed.
                LOG.debug("LLDB stream closed while sending command: $command")
            } else {
                LOG.warn("LLDB stream closed unexpectedly while sending command: $command", e)
            }
        } catch (e: Exception) {
            LOG.warn("Failed to send LLDB command: $command", e)
        }
    }

    /**
     * Waits for the next stop event from LLDB (breakpoint hit, signal, exit).
     * Returns `null` if the timeout expires.
     */
    fun waitForStopEvent(timeoutMs: Long = 30_000): StopEvent? {
        val event = stopEvents.poll(timeoutMs, TimeUnit.MILLISECONDS)
        return event
    }

    fun sendBreakpoint(filePath: String, line: Int) {
        sendCommand("breakpoint set --file \"$filePath\" --line $line")
    }

    fun sendBreakpointOnFunction(functionName: String) {
        sendCommand("breakpoint set --name $functionName")
    }

    /**
     * Connects LLDB to a generic GDB remote stub (not the Wasm process plugin).
     *
     * Issues `gdb-remote <host>:<port>` and waits for a stop event that confirms
     * the connection succeeded. The emulator (QEMU/Renode) must already be frozen
     * (started with `-S` / `StartGdbServer <port> true`) so that LLDB receives an
     * immediate stop event upon attach.
     *
     * @return `true` when a stop event arrives within [timeoutMs], `false` on timeout.
     * @throws ExecutionException when the stop event is a process exit (emulator crashed).
     */
    fun connectGdbRemote(
        host: String,
        port: Int,
        timeoutMs: Long = 15_000,
    ): Boolean {
        LOG.info("LLDB gdb-remote connect: $host:$port")
        sendCommand("gdb-remote $host:$port")
        val event = waitForStopEvent(timeoutMs)
        if (event is StopEvent.ProcessExited) {
            throw com.intellij.execution.ExecutionException(
                "The emulator exited (code ${event.exitCode}) before LLDB could attach via gdb-remote $host:$port."
            )
        }
        if (event == null) {
            LOG.warn("gdb-remote $host:$port: no stop event within ${timeoutMs}ms")
        } else {
            LOG.info("gdb-remote connected (event: $event)")
        }
        return event != null
    }

    /**
     * Sends a file/line breakpoint and returns `true` if LLDB resolved
     * it to at least one location (i.e. the output does NOT contain
     * "pending").
     */
    fun sendBreakpointAndCheckResolved(filePath: String, line: Int): Boolean {
        val output = sendCommandAndCollectOutput(
            "breakpoint set --file \"$filePath\" --line $line",
        )
        return output.none { "pending" in it }
    }

    /**
     * Sets an address breakpoint (`breakpoint set --address 0x<hex>`) and
     * waits up to [timeoutMs] for its outcome, which comes from an answer of
     * [ask]. Safe to call from any thread without external serialization.
     *
     * With [onlyWhenStopped], writes nothing while the program runs and returns an outcome with
     * [AddressBreakpointOutcome.notSent]. [onAnswer] gets the outcome of LLDB's answer, in time or late, under the
     * rules of [ask].
     */
    fun sendAddressBreakpointChecked(
        address: ULong,
        onlyWhenStopped: Boolean = false,
        timeoutMs: Long = 5_000,
        onAnswer: (AddressBreakpointOutcome) -> Unit = {},
    ): AddressBreakpointOutcome {
        val question = LldbQuestion.setBreakpoint("breakpoint set --address 0x${address.toString(16)}")
        var isSent = true
        val answer = ask(question, timeoutMs, onlyWhenStopped, onNotSent = { isSent = false }) { onAnswer(addressBreakpointOutcome(it)) }
        if (!isSent) return AddressBreakpointOutcome(breakpointId = null, resolved = false, error = null, notSent = true)
        return addressBreakpointOutcome(answer)
    }

    /**
     * Deletes one breakpoint by its LLDB id. With [onlyWhenStopped], writes nothing while the program runs.
     *
     * @return `false` if nothing was written because the program runs.
     */
    fun removeBreakpointById(id: Int, onlyWhenStopped: Boolean = false): Boolean {
        synchronized(runStateLock) {
            if (onlyWhenStopped && isRunning) return false
            val wasRunning = isRunning
            sendCommand("breakpoint delete $id")
            if (wasRunning) followChange()
            return true
        }
    }

    /**
     * Call it under [runStateLock], after writing a breakpoint change, if the program ran before. The stop of the change
     * can be read as soon as the change is written, so [isRunning] is too late then.
     */
    private fun followChange() {
        val change = ChangeWhileRunning()
        changeWhileRunning = change
        sendCommand("apropos ${change.marker}")
    }

    /** `true` once a wait of [ask] has ended without an answer. Never becomes `false` again. */
    @Volatile
    var hasTimedOutQuestion = false
        private set

    /**
     * Asks LLDB a [question] and waits up to [timeoutMs] for the line tagged with the question's own id. No other output
     * can answer it. With a [timeoutMs] of 0 the question is written and the call returns at once.
     *
     * Wire format: `script lldb.hexana_ask('<id>', '<kind>', '<argument, UTF-8 in Base64>')`, answered by one line
     * `__HEXANA_ANSWER_<id>__<JSON>__HEXANA_ANSWER_END__`. JSON fields: `error` and `output` (texts), `id`, `locations`
     * and `resolved` (numbers) for a breakpoint, `ids` (list of numbers) for the first-stop checks. One line
     * `script exec(__import__('base64')...` before the first question installs the function.
     *
     * An LLDB without Python gets [plainCommands] between two `apropos __HEXANA_PLAIN_...` commands instead, whose reply
     * repeats the word. [parsePlainAnswer] reads the output between them. The same is done if LLDB has not told in time
     * whether it has Python, because these commands work in every LLDB.
     *
     * With [onlyWhenStopped], nothing is written while the program runs, and [onNotSent] is called.
     *
     * [onAnswer] runs once, on LLDB's output thread, in time or late, and before the waiting caller wakes. It must only
     * record data or hand work to another thread, because LLDB's output is not read meanwhile.
     *
     * @return the answer, or `null` if none came in time.
     */
    fun ask(
        question: LldbQuestion,
        timeoutMs: Long,
        onlyWhenStopped: Boolean = false,
        onNotSent: () -> Unit = {},
        onAnswer: (LldbAnswer) -> Unit = {},
    ): LldbAnswer? {
        val timeLeftMs = timeLeft(timeoutMs)
        val canAsk = !destroyed && !debuggeeExited && !(onlyWhenStopped && isRunning)
        val usePython = if (canAsk) isPythonConfirmed(timeoutMs) else python.getNow(false)
        val open = sendQuestion(question, usePython, onlyWhenStopped, onAnswer)
        if (open == null) {
            onNotSent()
            return null
        }
        return awaitAnswer(open, timeLeftMs())
    }

    /**
     * Waits at most half of [timeoutMs] for [hasPython]. The command itself has to be written before the limit of the caller,
     * who may resume the program then.
     */
    private fun isPythonConfirmed(timeoutMs: Long): Boolean = hasPython(timeoutMs / 2) == true

    private fun timeLeft(timeoutMs: Long): () -> Long {
        val endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return { TimeUnit.NANOSECONDS.toMillis(endNanos - System.nanoTime()).coerceAtLeast(0) }
    }

    /** Writes [question]. Returns `null` if it was not sent because the program runs. */
    private fun sendQuestion(
        question: LldbQuestion,
        usePython: Boolean,
        onlyWhenStopped: Boolean,
        onAnswer: (LldbAnswer) -> Unit,
    ): OpenQuestion? {
        val open = OpenQuestion(question, onAnswer)
        synchronized(runStateLock) {
            if (onlyWhenStopped && isRunning) return null
            if (destroyed || debuggeeExited) {
                open.answer.complete(null)
                return open
            }
            openQuestions[open.id] = open
            val wasRunning = isRunning
            if (usePython) {
                if (!questionCodeInstalled) {
                    questionCodeInstalled = true
                    sendCommand(INSTALL_QUESTION_CODE)
                }
                sendCommand("script lldb.hexana_ask('${open.id}', '${question.kind}', '${question.argument.encodeBase64()}')")
            } else {
                sendCommand("apropos __HEXANA_PLAIN_${PLAIN_START}_${open.id}__")
                question.plainCommands(open.plainName).forEach(::sendCommand)
                sendCommand("apropos __HEXANA_PLAIN_${PLAIN_END}_${open.id}__")
            }
            if (wasRunning && question.changesBreakpoints) followChange()
            if (isLldbTerminated) open.answer.complete(null)
        }
        return open
    }

    private fun awaitAnswer(question: OpenQuestion, timeoutMs: Long): LldbAnswer? {
        val answer = try {
            question.answer.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        }
        if (answer == null) hasTimedOutQuestion = true
        return answer
    }

    /**
     * On Windows, LLDB's JIT loader GDB plugin does not automatically
     * process JIT debug symbols registered via the GDB JIT interface.
     * This method manually reads `__jit_debug_descriptor.relevant_entry`
     * from the inferior's memory, extracts the in-memory ELF object
     * (symfile_addr + symfile_size), writes it to a temporary file,
     * loads it into LLDB, and then searches the loaded module's line
     * tables for addresses matching the given file/line breakpoints.
     *
     * Must be called while the process is stopped at
     * `__jit_debug_register_code`.
     *
     * @param breakpoints list of (basename, line) pairs to resolve.
     * @return list of hex addresses that were found and set as
     *         address breakpoints, empty if nothing resolved.
     */
    fun loadJitObjectAndResolveBreakpoints(
        tempDir: String,
        breakpoints: List<Pair<String, Int>>,
    ): List<String> {
        val bpListPy = breakpoints.joinToString(",") { (file, line) ->
            "('${file.replace("'", "\\'")}',${line})"
        }
        val escapedTempDir = tempDir.replace("\\", "/")
        // Build a multi-line Python script that will be written to a
        // temp file and executed via `command script import`.
        val pythonLines = listOf(
            "import struct, os, lldb",
            "t = lldb.debugger.GetSelectedTarget()",
            "p = t.GetProcess()",
            "e = t.GetByteOrder()",
            "ps = t.GetAddressByteSize()",
            "syms = [s for s in t.FindSymbols('__jit_debug_descriptor')]",
            "ok = len(syms) > 0",
            "if not ok:",
            "    gvs = t.FindGlobalVariables('__jit_debug_descriptor', 1)",
            "    if gvs.GetSize() > 0:",
            "        ok = True",
            "",
            "print('DIAG:syms=%d ok=%s' % (len(syms), ok))",
            "desc_addr = 0",
            "if ok and len(syms) > 0:",
            "    desc_addr = syms[0].GetSymbol().GetStartAddress().GetLoadAddress(t)",
            "elif ok:",
            "    gv = t.FindGlobalVariables('__jit_debug_descriptor', 1).GetValueAtIndex(0)",
            "    desc_addr = gv.GetLoadAddress() if gv else 0",
            "    ok = desc_addr != 0 and desc_addr != 0xFFFFFFFFFFFFFFFF",
            "",
            "print('DIAG:desc_addr=0x%x' % desc_addr)",
            "err = lldb.SBError()",
            "desc_bytes = p.ReadMemory(desc_addr, 4+4+ps+ps, err) if ok else b''",
            "ok = ok and err.Success() and len(desc_bytes) >= 4+4+ps+ps",
            "print('DIAG:desc_read ok=%s err=%s len=%d' % (ok, err, len(desc_bytes)))",
            "bo = '<' if e == lldb.eByteOrderLittle else '>'",
            "pfmt = bo + ('Q' if ps == 8 else 'I')",
            "action = struct.unpack_from(bo+'I', desc_bytes, 4)[0] if ok else -1",
            "rel_entry = struct.unpack_from(pfmt, desc_bytes, 8)[0] if ok else 0",
            "first_entry = struct.unpack_from(pfmt, desc_bytes, 8+ps)[0] if ok else 0",
            "print('DIAG:action=%d rel_entry=0x%x first_entry=0x%x' % (action, rel_entry, first_entry))",
            "print('DIAG:desc_hex=%s' % (desc_bytes.hex() if ok else 'N/A'))",
            "if rel_entry == 0 and first_entry != 0:",
            "    rel_entry = first_entry",
            "",
            "ok = ok and rel_entry != 0",
            "entry_bytes = p.ReadMemory(rel_entry, ps+ps+ps+8, err) if ok else b''",
            "ok = ok and err.Success() and len(entry_bytes) >= ps+ps+ps+8",
            "print('DIAG:entry_read ok=%s err=%s' % (ok, err))",
            "sym_addr = struct.unpack_from(pfmt, entry_bytes, ps+ps)[0] if ok else 0",
            "sym_size = struct.unpack_from(bo+'Q', entry_bytes, ps+ps+ps)[0] if ok else 0",
            "print('DIAG:sym_addr=0x%x sym_size=%d' % (sym_addr, sym_size))",
            "ok = ok and sym_addr != 0 and sym_size > 0 and sym_size < 100*1024*1024",
            "obj_bytes = p.ReadMemory(sym_addr, sym_size, err) if ok else b''",
            "ok = ok and err.Success() and len(obj_bytes) == sym_size",
            "print('DIAG:obj_read ok=%s err=%s len=%d' % (ok, err, len(obj_bytes)))",
            "fp = os.path.join('$escapedTempDir', 'jit_obj_' + hex(sym_addr) + '.elf') if ok else ''",
            "if ok:",
            "    with open(fp, 'wb') as f:",
            "        f.write(obj_bytes)",
            "    print('DIAG:wrote %s (%d bytes)' % (fp, len(obj_bytes)))",
            "",  // end of if block
            "mod = t.AddModule(fp, '', None) if ok else None",
            "print('DIAG:mod=%s valid=%s' % (mod, mod.IsValid() if mod else False))",
            "ok = ok and mod is not None and mod.IsValid()",
            "if ok:",
            "    for i in range(mod.GetNumSections()):",
            "        sec = mod.GetSectionAtIndex(i)",
            "        t.SetSectionLoadAddress(sec, sym_addr + sec.GetFileOffset())",
            "",  // end of if block
            "bps = [$bpListPy]",
            "found = []",
            // First try the manually-loaded JIT module (if descriptor was populated).
            "if ok:",
            "    ncu = mod.GetNumCompileUnits()",
            "    print('DIAG:compile_units=%d' % ncu)",
            "    for ci in range(ncu):",
            "        cu = mod.GetCompileUnitAtIndex(ci)",
            "        nle = cu.GetNumLineEntries()",
            "        print('DIAG:cu[%d] line_entries=%d file=%s' % (ci, nle, cu.GetFileSpec()))",
            "        for li in range(min(nle, 5)):",
            "            le = cu.GetLineEntryAtIndex(li)",
            "            fs = le.GetFileSpec()",
            "            fn = fs.GetFilename() if fs.IsValid() else ''",
            "            ln = le.GetLine()",
            "            print('DIAG:  entry[%d] file=%s line=%d' % (li, fn, ln))",
            "        for li in range(nle):",
            "            le = cu.GetLineEntryAtIndex(li)",
            "            fs = le.GetFileSpec()",
            "            fn = fs.GetFilename() if fs.IsValid() else ''",
            "            ln = le.GetLine()",
            "            for (bf, bl) in bps:",
            "                if fn == bf and ln == bl:",
            "                    addr = le.GetStartAddress().GetLoadAddress(t)",
            "                    if addr != lldb.LLDB_INVALID_ADDRESS and addr not in found:",
            "                        found.append(addr)",
            "",  // end of if block
            // Fallback: if the descriptor was empty (wasmtime on Windows ARM64
            // never populates it), search ALL modules in the target. The
            // built-in JIT loader (plugin.jit-loader.gdb.enable) may have
            // loaded JIT objects that we can find line entries in.
            "if not found:",
            "    print('DIAG:fallback scanning all %d target modules' % t.GetNumModules())",
            "    for mi in range(t.GetNumModules()):",
            "        m = t.GetModuleAtIndex(mi)",
            "        ncu2 = m.GetNumCompileUnits()",
            "        if ncu2 == 0:",
            "            continue",
            "        for ci2 in range(ncu2):",
            "            cu2 = m.GetCompileUnitAtIndex(ci2)",
            "            nle2 = cu2.GetNumLineEntries()",
            "            for li2 in range(nle2):",
            "                le2 = cu2.GetLineEntryAtIndex(li2)",
            "                fs2 = le2.GetFileSpec()",
            "                fn2 = fs2.GetFilename() if fs2.IsValid() else ''",
            "                ln2 = le2.GetLine()",
            "                for (bf, bl) in bps:",
            "                    if fn2 == bf and ln2 == bl:",
            "                        addr2 = le2.GetStartAddress().GetLoadAddress(t)",
            "                        if addr2 != lldb.LLDB_INVALID_ADDRESS and addr2 not in found:",
            "                            found.append(addr2)",
            "                            print('DIAG:fallback found addr=0x%x in module=%s cu=%s' % (addr2, m, cu2.GetFileSpec()))",
            "",  // end of if block
            "print('DIAG:bps=%s found=%s' % (bps, found))",
            "if found:",
            "    for a in found:",
            "        lldb.debugger.HandleCommand('breakpoint set --address 0x%x' % a)",
            "        print('RESOLVED:0x%x' % a)",
            "else:",
            "    print('NONE')",
            "",  // end of if/else block
        )
        val output = sendPythonScriptAndCollectOutput(pythonLines, timeoutMs = 30_000)
        val resolved = output.filter { "RESOLVED:" in it }.map { it.substringAfter("RESOLVED:").trim() }
        if (resolved.isNotEmpty()) {
            LOG.debug("JIT breakpoints resolved at: $resolved")
        } else {
            LOG.warn("JIT object load/resolve produced no matches: ${output.joinToString(" ")}")
        }
        return resolved
    }

    /**
     * Dumps every ELF image registered with the GDB JIT interface
     * (`__jit_debug_descriptor`) from the inferior's memory into
     * [tempDir], one file per registered entry.
     *
     * Wasmtime registers one image per compiled module; each contains
     * the `.wasmtime.addrmap` section with the `.text` address patched
     * to the real load address of the JIT-compiled code, which is what
     * [org.jetbrains.hexana.shared.WasmtimeAddrmap] consumes.
     *
     * Must be called while the process is stopped.
     *
     * @return absolute paths of the dumped image files, empty when the
     *         descriptor is absent or has no populated entries (e.g.
     *         wasmtime on Windows ARM64).
     */
    fun dumpJitImages(tempDir: String): List<String> {
        val escapedTempDir = tempDir.replace("\\", "/")
        val pythonLines = listOf(
            "import struct, os, lldb",
            "t = lldb.debugger.GetSelectedTarget()",
            "p = t.GetProcess()",
            "e = t.GetByteOrder()",
            "ps = t.GetAddressByteSize()",
            "bo = '<' if e == lldb.eByteOrderLittle else '>'",
            "pfmt = bo + ('Q' if ps == 8 else 'I')",
            "syms = [s for s in t.FindSymbols('__jit_debug_descriptor')]",
            "desc_addr = syms[0].GetSymbol().GetStartAddress().GetLoadAddress(t) if syms else 0",
            "err = lldb.SBError()",
            "desc = p.ReadMemory(desc_addr, 8 + ps + ps, err) if desc_addr else b''",
            "first = struct.unpack_from(pfmt, desc, 8 + ps)[0] if err.Success() and len(desc) >= 8 + ps + ps else 0",
            "entry = first",
            "i = 0",
            "while entry and i < 64:",
            "    eb = p.ReadMemory(entry, ps * 3 + 8, err)",
            "    if not err.Success() or len(eb) < ps * 3 + 8:",
            "        break",
            "    nxt = struct.unpack_from(pfmt, eb, 0)[0]",
            "    sym_addr = struct.unpack_from(pfmt, eb, ps * 2)[0]",
            "    sym_size = struct.unpack_from(bo + 'Q', eb, ps * 3)[0]",
            "    if sym_addr and 0 < sym_size < 100 * 1024 * 1024:",
            "        img = p.ReadMemory(sym_addr, sym_size, err)",
            "        if err.Success() and len(img) == sym_size:",
            "            fp = os.path.join('$escapedTempDir', 'jit_img_%d_%x.elf' % (i, sym_addr))",
            "            with open(fp, 'wb') as f:",
            "                f.write(img)",
            "            print('JITIMG:%s' % fp)",
            "    entry = nxt",
            "    i += 1",
            "",  // end of while block
        )
        val output = sendPythonScriptAndCollectOutput(pythonLines, timeoutMs = 30_000)
        val paths = output.filter { "JITIMG:" in it }.map { it.substringAfter("JITIMG:").trim() }
        if (paths.isEmpty()) {
            LOG.warn("dumpJitImages: no JIT images found: ${output.joinToString(" ")}")
        } else {
            LOG.debug("dumpJitImages: dumped ${paths.size} image(s): $paths")
        }
        return paths
    }

    fun sendSourceMap(from: String, to: String) {
        sendCommand("settings set target.source-map \"$from\" \"$to\"")
    }

    fun removeAllBreakpoints() {
        sendCommand("breakpoint delete -f")
    }

    fun resume() {
        LOG.debug("LLDB resume() called, debuggeeExited=$debuggeeExited")
        // A stop is handled while stop events are suppressed. The next hit can follow at once and must not be dropped.
        suppressStopEvents = false
        sendRunCommand("continue", isStep = false)
    }

    /**
     * Resumes the program if its current stop is only a side effect of a breakpoint change.
     *
     * LLDB interrupts a running program to change a breakpoint. WAMR answers the interrupt with `SIGTRAP`, which LLDB
     * then reports as a stop without a breakpoint id instead of resuming. LLDB finishes the change only when the program
     * has stopped, which takes seconds if the program sleeps in a host function. A stop long after the finished change
     * has another cause and stays. A stop after [pause] or after a step is the user's and stays too.
     *
     * @return `true` if the program was resumed.
     */
    fun resumeAfterBreakpointChange(): Boolean {
        synchronized(runStateLock) {
            val change = changeWhileRunning ?: return false
            if (pauseRequested || lastRunCommandWasStep || !lastStopWasSigtrap) return false
            change.finishedAtNanos?.let { if (lastStopAtNanos - it > CHANGE_STOP_WINDOW_NANOS) return false }
            resume()
            return true
        }
    }

    private fun sendRunCommand(command: String, isStep: Boolean) {
        synchronized(runStateLock) {
            isRunning = true
            lastRunCommandWasStep = isStep
            changeWhileRunning = null
            pauseRequested = false
            sendCommand(command)
        }
    }

    fun pause() {
        synchronized(runStateLock) {
            pauseRequested = true
            sendCommand("process interrupt")
        }
    }

    fun stepOver() {
        sendRunCommand("next", isStep = true)
    }

    fun stepInto() {
        sendRunCommand("step", isStep = true)
    }

    fun stepOut() {
        sendRunCommand("finish", isStep = true)
    }

    /**
     * Issues `thread step-inst` to LLDB: steps exactly one wasm instruction
     * (the step-into variant for instruction-level stepping).
     *
     * Used by [WasmtimeGdbDebugProcess] when the Wasm disassembly tab is
     * selected, so the user steps by individual wasm instructions rather than
     * source lines.
     */
    fun stepInstInto() {
        sendRunCommand("thread step-inst", isStep = true)
    }

    /**
     * Issues `thread step-inst-over` to LLDB: steps exactly one wasm
     * instruction without entering called functions (step-over variant).
     *
     * Used by [WasmtimeGdbDebugProcess] when the Wasm disassembly tab is
     * selected.
     */
    fun stepInstOver() {
        sendRunCommand("thread step-inst-over", isStep = true)
    }

    fun runProcess() {
        LOG.debug("LLDB runProcess() called")
        sendRunCommand("run", isStep = false)
    }

    /**
     * Temporarily suppresses stop-event detection on incoming LLDB
     * output lines for the duration of [block]. This is intended for
     * code paths that issue informational LLDB commands (like
     * `frame info`) whose output may echo stop reasons but should
     * not be treated as new process stops.
     */
    internal inline fun <T> withStopEventsSuppressed(block: () -> T): T {
        suppressStopEvents = true
        try {
            return block()
        } finally {
            suppressStopEvents = false
        }
    }

    /**
     * Sends [command] to LLDB and collects the output lines produced
     * by that command. A unique end-of-response marker is emitted after
     * the real command so the collector knows when all output has arrived.
     *
     * Stop-event detection is suppressed while the response is being
     * collected so that output echoing stop reasons (e.g. `bt` printing
     * `stop reason = breakpoint 1.1`) does not trigger spurious events.
     *
     * This method blocks the calling thread until the response is
     * fully collected or the [timeoutMs] expires.
     *
     * @return the collected output lines, or an empty list on timeout.
     */
    /**
     * Sends a multi-line Python script to LLDB by writing it to a
     * temporary file and executing it with `command script import`.
     * This avoids both the semicolon-as-command-separator issue on
     * Windows and the problematic interactive Python REPL exit
     * (`quit()` can kill LLDB on some platforms).
     *
     * The [commandLock] is held for the entire send-wait-cleanup cycle,
     * serializing this with [sendCommandAndCollectOutput].
     */
    fun sendPythonScriptAndCollectOutput(
        pythonLines: List<String>,
        timeoutMs: Long = 5_000,
    ): List<String> {
        if (destroyed || debuggeeExited) return emptyList()
        commandLock.lock()
        try {
            if (hasPython(timeoutMs) == false) {
                LOG.debug("Skipping a script, LLDB has no Python")
                return emptyList()
            }
            val marker = "__HEXANA_END_${System.nanoTime()}__"

            // Write the Python script to a temp file, appending the
            // end-marker print so we know when output is complete.
            val scriptFile = java.nio.file.Files.createTempFile("hexana_lldb_", ".py")
            try {
                val scriptContent = buildString {
                    for (line in pythonLines) {
                        appendLine(line)
                    }
                    appendLine("print(\"$marker\")")
                }
                scriptFile.toFile().writeText(scriptContent)

                val latch = CountDownLatch(1)
                val collector = mutableListOf<String>()

                synchronized(responseLock) {
                    responseCollector = collector
                    responseLatch = latch
                    responseEndMarker = marker
                }

                // Execute the script file. Using forward slashes works
                // on both Windows and Unix LLDB.
                val path = scriptFile.toAbsolutePath().toString().replace("\\", "/")
                sendCommand("command script import \"$path\"")

                val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)

                synchronized(responseLock) {
                    responseCollector = null
                    responseLatch = null
                    responseEndMarker = null
                }

                if (!completed && !destroyed) {
                    LOG.warn("Timed out collecting Python script output")
                }
                return collector.toList()
            } finally {
                try {
                    java.nio.file.Files.deleteIfExists(scriptFile)
                } catch (_: Exception) {
                    // best-effort cleanup
                }
            }
        } finally {
            commandLock.unlock()
        }
    }

    /**
     * Sends [command] to LLDB and collects all output lines until the
     * end-fence marker appears or [timeoutMs] elapses.
     *
     * The [commandLock] is held for the entire send-wait-cleanup cycle so
     * that at most one collect-output call is in-flight at a time. Sequences
     * of related commands (e.g. `frame select` followed by `expression`) are
     * still caller-composed and must be issued from a single call site or
     * under external coordination.
     */
    fun sendCommandAndCollectOutput(
        command: String,
        timeoutMs: Long = 5_000,
    ): List<String> {
        if (destroyed || debuggeeExited) {
            LOG.debug("sendCommandAndCollectOutput: skipped (destroyed=$destroyed, debuggeeExited=$debuggeeExited) cmd=$command")
            return emptyList()
        }
        commandLock.lock()
        try {
            LOG.debug("sendCommandAndCollectOutput: cmd=$command, timeoutMs=$timeoutMs")
            val timeLeftMs = timeLeft(timeoutMs)
            val usePython = isPythonConfirmed(timeoutMs)

            val marker = "__HEXANA_END_${System.nanoTime()}__"
            val latch = CountDownLatch(1)
            val collector = mutableListOf<String>()

            synchronized(responseLock) {
                responseCollector = collector
                responseLatch = latch
                responseEndMarker = marker
            }

            sendCommand(command)
            // The marker is printed by LLDB's built-in Python, so it
            // appears in the normal output stream right after the command
            // output finishes. Without Python, `apropos` finds nothing and
            // repeats the marker in its reply, on the same stream.
            sendCommand(if (usePython) "script print(\"$marker\")" else "apropos $marker")

            val completed = latch.await(timeLeftMs(), TimeUnit.MILLISECONDS)

            synchronized(responseLock) {
                responseCollector = null
                responseLatch = null
                responseEndMarker = null
            }

            if (!completed && !destroyed) {
                LOG.warn("Timed out collecting output for LLDB command: $command (collected so far: $collector)")
            }
            LOG.debug("sendCommandAndCollectOutput: result for '$command' = $collector")
            return collector.toList()
        } finally {
            commandLock.unlock()
        }
    }

    /**
     * Sends a raw GDB-remote packet via LLDB's
     * `process plugin packet send` command and returns the hex payload
     * from the `response:` line.
     *
     * Example for wasmtime 44+ gdbstub operand-stack queries:
     * ```
     *   packet: qWasmStackValue:0;0
     *   response: 03000000
     * ```
     * The payload is 4 bytes for i32/f32 values and 8 bytes for i64/f64,
     * encoded as little-endian hex.
     *
     * @param packet   the raw packet string (without `$`, `#`, or checksum).
     * @param timeoutMs how long to wait for the fenced LLDB response.
     * @return the trimmed hex string after `"response: "`, or `null` when
     *         the stub returns an empty response, the process has exited,
     *         or the response line is absent.
     */
    fun sendRawPacket(packet: String, timeoutMs: Long = 2_000): String? {
        val lines = sendCommandAndCollectOutput(
            "process plugin packet send $packet",
            timeoutMs = timeoutMs,
        )
        return org.jetbrains.hexana.shared.parseRawPacketResponse(lines)
    }

    /**
     * Re-offers a stop event back into the queue so it can be
     * consumed by the event loop. This is used when a stop event
     * (e.g. [StopEvent.ProcessExited]) is consumed during setup
     * but must still be processed by the main event loop.
     */
    fun reofferStopEvent(event: StopEvent) {
        LOG.debug("reofferStopEvent: $event, queueSize=${stopEvents.size}")
        acceptStopEvent(event)
    }

    /**
     * Queries LLDB for the current process state via `process status`.
     * If the output contains "Process exited", sets [debuggeeExited]
     * and offers a [StopEvent.ProcessExited] into the queue.
     *
     * This is a watchdog mechanism for Windows where LLDB sometimes
     * fails to spontaneously output the "Process exited" line after
     * the debuggee terminates, leaving the event loop spinning.
     *
     * A stop in the output is queued too, but only if the program counted as
     * running, so that the stop was missed. For a stopped program LLDB repeats
     * the stop that was already handled, and handling it again could resume the
     * program, for example after its breakpoint was removed.
     *
     * @return `true` if the process has exited.
     */
    fun queryProcessExited(): Boolean {
        if (debuggeeExited || destroyed) return debuggeeExited
        // Read before asking: the user can resume while LLDB's answer still describes the old stop.
        val wasRunning = isRunning
        val lines = sendCommandAndCollectOutput("process status", timeoutMs = 3_000)
        LOG.debug("queryProcessExited: process status output=$lines")
        // The onTextAvailable listener already parses "Process exited"
        // lines and queues ProcessExited events (even inside a response).
        // Check whether debuggeeExited was set as a side effect.
        if (debuggeeExited) {
            LOG.debug("queryProcessExited: detected exit via process status")
            return true
        }
        // The second check is for a stop that was queued in the normal way meanwhile.
        if (!wasRunning || !isRunning) return false
        for (line in lines) {
            val event = parseStopEvent(line) ?: continue
            LOG.debug("queryProcessExited: re-offering process-status stop event=$event")
            acceptStopEvent(event, line)
            break
        }
        return false
    }

    /**
     * Drains all pending stop events from the queue without blocking.
     *
     * This is useful before starting the event loop in scenarios where
     * LLDB has already produced stop events (e.g. the initial
     * `stop reason = trace` from a `process connect` to WAMR) that
     * should not be processed as user-visible stops.
     */
    fun drainPendingStopEvents() {
        var count = 0
        while (stopEvents.poll() != null) {
            count++
        }
        if (count > 0) {
            LOG.debug("Drained $count pending stop event(s)")
        }
    }

    /**
     * Ends the LLDB session. By default the debuggee is killed; with [detach]
     * it is detached instead, so a process the IDE attached to keeps running.
     */
    fun destroy(detach: Boolean = false) {
        LOG.debug("LLDB destroy(detach=$detach) called, debuggeeExited=$debuggeeExited, isRunning=$isRunning")
        // Like every other command, so that another thread's command is not cut in two and none follows `quit`.
        synchronized(runStateLock) {
            try {
                if (detach) {
                    // `process detach` needs a stopped process.
                    if (isRunning) {
                        writer.write("process interrupt")
                        writer.newLine()
                    }
                    writer.write("process detach")
                } else {
                    writer.write("process kill")
                }
                writer.newLine()
                writer.write("quit")
                writer.newLine()
                writer.flush()
            } catch (_: Exception) {
                // Ignore — process may already be dead
            }
            destroyed = true
        }
    }

    /**
     * Parses an LLDB output line looking for a stop reason.
     *
     * Delegates to the shared [parseLldbStopEvent] parser and
     * converts the result to the local [StopEvent] type. Changes no
     * state, see [acceptStopEvent].
     */
    private fun parseStopEvent(line: String): StopEvent? {
        val shared = parseLldbStopEvent(line) ?: return null
        return when (shared) {
            is LldbStopEvent.BreakpointHit -> StopEvent.BreakpointHit(
                threadId = shared.threadId,
                breakpointId = shared.breakpointId,
                breakpointIds = shared.breakpointIds,
            )
            is LldbStopEvent.Stepped -> StopEvent.Stepped
            is LldbStopEvent.StoppedAtEntry -> StopEvent.StoppedAtEntry
            is LldbStopEvent.ProcessExited -> StopEvent.ProcessExited(shared.exitCode)
        }
    }

    sealed class StopEvent {
        /** See [LldbStopEvent.BreakpointHit]: [breakpointIds] holds every id of the stop, [breakpointId] the first one. */
        data class BreakpointHit(
            val threadId: Int,
            val breakpointId: String,
            val breakpointIds: List<String> = listOf(breakpointId).filter { it.isNotEmpty() },
        ) : StopEvent()
        data object Stepped : StopEvent()
        data object StoppedAtEntry : StopEvent()
        data class ProcessExited(val exitCode: Int) : StopEvent()
    }

    companion object {
        private val LOG = Logger.getInstance(LldbCommunicator::class.java)

        /**
         * Prefix that LLDB uses when echoing commands back in output.
         * Lines starting with this prefix are command echoes and should
         * be filtered out of collected command responses.
         */
        private const val LLDB_PROMPT_PREFIX = "(lldb) "

        private const val SIGTRAP_STOP = "stop reason = signal SIGTRAP"

        /** `1 location added to breakpoint 2`. LLDB prints it when a module that it has just read has code for the breakpoint. */
        private val LOCATION_ADDED = Regex("""^\s*\d+ locations? added to breakpoint (\d{1,9})\b""")

        private const val CHANGE_TAG = "__HEXANA_CHANGED_"

        /** How long after LLDB finished a breakpoint change its own stop can be printed. It takes a few milliseconds. */
        private val CHANGE_STOP_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2)

        private const val PYTHON_PROBE = "__HEXANA_PYTHON__"

        /** The reply of `apropos` to a marker around a plain question. The quotes tell it from LLDB's echo of the command. */
        private const val PLAIN_START = "START"
        private const val PLAIN_END = "END"
        private val PLAIN_MARKER_REGEX = Regex("""'__HEXANA_PLAIN_($PLAIN_START|$PLAIN_END)_([0-9a-f-]+)__'""")

        /** Starts every answer of [ask]. LLDB's echo of a question does not contain it. */
        private const val ANSWER_TAG = "__HEXANA_ANSWER_"
        private val ANSWER_REGEX = Regex("""__HEXANA_ANSWER_([0-9a-fA-F-]+)__(.*?)__HEXANA_ANSWER_END__""")
    }
}
