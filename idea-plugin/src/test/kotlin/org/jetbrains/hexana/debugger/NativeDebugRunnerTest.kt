package org.jetbrains.hexana.debugger

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dap.DebugAdapterSupportProvider
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.hexana.debugger.api.NativeDebugProvider
import org.jetbrains.hexana.debugger.api.NativeDebugTarget
import org.jetbrains.hexana.debugger.api.NativeDebugTarget.LocalProgram
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files

class NativeDebugRunnerTest : NativeDebugTestCase() {
    private val debugId = DefaultDebugExecutor.EXECUTOR_ID

    private class ThrowingProvider : NativeDebugProvider {
        override fun isApplicable(profile: RunProfile): Boolean = error("isApplicable is broken")
        override fun canPutLineBreakpoint(file: VirtualFile, line: Int, project: Project): Boolean = error("canPutLineBreakpoint is broken")
        override fun prepareTarget(environment: ExecutionEnvironment): NativeDebugTarget = error("must not be called")
    }

    /** A project with a provider, and an adapter that can start sessions. */
    private fun openReady(): Project {
        assumeSupportedSystem()
        registerProvider()
        useAdapter(ScriptedAdapter.create(folder, ScriptedAdapter.Mode.LAUNCH_ANSWERED_FIRST).script)
        val executable = writeExecutable("program")
        provider.prepare = { LocalProgram(program(executable)) }
        return openProject()
    }

    private fun assertDebugWorks(project: Project) {
        val session = debugWithSession(project)
        session.stop()
        waitForEnd(session)
    }

    @Test
    fun offersDebugOnlyForApplicableProfiles() {
        assumeSupportedSystem()
        registerProvider()
        assertEquals(NATIVE_RUNNER_ID, runnerId(debugId, FakeProfile()))
        // The platform's own runner takes every profile for Run.
        assertFalse(NATIVE_RUNNER_ID == runnerId(DefaultRunExecutor.EXECUTOR_ID, FakeProfile()))
        assertFalse(NATIVE_RUNNER_ID == runnerId(debugId, OtherProfile()))
    }

    @Test
    fun breakpointOnlyWhereProviderAllows() {
        assumeSupportedSystem()
        val source = virtualFile(writeSource())
        val other = virtualFile(writeSource("main.txt"))
        assertFalse("without a provider", lineType().canPutAt(source, 1, project))
        registerProvider()
        assertTrue(lineType().canPutAt(source, 1, project))
        assertFalse("another line", lineType().canPutAt(source, 0, project))
        assertFalse("another file", lineType().canPutAt(other, 1, project))
    }

    @Test
    fun throwingProviderDoesNotHideOthers() {
        assumeSupportedSystem()
        registerProvider(ThrowingProvider())
        registerProvider()
        val source = virtualFile(writeSource())
        val messages = logged {
            assertEquals(NATIVE_RUNNER_ID, runnerId(debugId, FakeProfile()))
            assertTrue(lineType().canPutAt(source, 1, project))
        }
        assertTrue("the exception is not in the log: $messages", messages.any { "is broken" in it })
    }

    @Test
    fun firstOfTwoProvidersWinsWithWarning() {
        val project = openReady()
        val second = object : FakeProvider() {}
        registerProvider(second)
        provider.prepare = { throw ExecutionException("first") }
        second.prepare = { throw ExecutionException("second") }

        lateinit var attempt: Attempt
        val messages = logged {
            attempt = debug(project)
            waitUntil("the start does not end") { attempt.notStarted.isNotEmpty() }
        }
        assertEquals("first", attempt.error)
        assertEquals(0, second.prepared.get())
        val names = listOf(provider, second).map { it.javaClass.name }
        assertTrue("no warning with $names: $messages", messages.any { message -> names.all { it in message } })
    }

    /** For example, `isApplicable` started to throw between the check for the button and the click. */
    @Test
    fun noProviderAnyMore() {
        assumeSupportedSystem()
        var answers = true
        val leaving = object : FakeProvider() {
            override fun isApplicable(profile: RunProfile): Boolean = answers && super.isApplicable(profile)
        }
        registerProvider(leaving)

        val attempt = debugWithoutSession(openProject(), FakeProfile("my program")) { answers = false }

        assertEquals("No language plugin offers to debug my program any more. The IDE log may say why.", attempt.error)
        assertTrue(attempt.notStarted.single().single() is ExecutionException)
        assertEquals(0, leaving.prepared.get())
    }

    @Test
    fun untrustedProject() {
        val project = openReady()
        // In tests every project is trusted unless this is switched off.
        setSystemProperty("idea.trust.headless.disabled", "false")
        TrustedProjects.setProjectTrusted(project, false)
        assertFalse("the project is still trusted, so this test proves nothing", TrustedProjects.isProjectTrusted(project))
        assertEquals(
            "Debugging builds and runs code of this project. Trust the project first.",
            debugWithoutSession(project).error,
        )
        assertEquals(0, provider.prepared.get())
    }

    /** The session would hang without a breakpoint, or fail with an internal error. */
    @Test
    fun unregisteredBreakpointTypeIsRefused() {
        val project = openReady()
        provider.lineType = OwnLineType::class.java
        val expected = "Cannot debug my program: its language plugin uses the breakpoint type ${OwnLineType::class.java.name}, " +
            "which is not registered."

        val attempt = debugWithoutSession(project, FakeProfile("my program"))
        assertEquals(expected, attempt.error)
        assertTrue(attempt.notStarted.single().single() is ExecutionException)

        // The class that the provider names has to be registered itself.
        registerLineType(OwnLineSubtype())
        assertEquals(expected, debugWithoutSession(project, FakeProfile("my program")).error)
        assertEquals("the program was built", 0, provider.prepared.get())

        registerLineType(OwnLineType())
        assertDebugWorks(project)
    }

    @Test
    fun throwingBreakpointTypeIsLikeNoProvider() {
        val project = openReady()
        val throwing = object : FakeProvider() {
            override fun lineBreakpointType(): Class<out XLineBreakpointType<*>> = error("lineBreakpointType is broken")
        }
        val working = provider
        val mask = Disposer.newDisposable(testRootDisposable)
        ExtensionTestUtil.maskExtensions(PROVIDERS, listOf(throwing), mask)

        lateinit var attempt: Attempt
        val messages = logged {
            attempt = debug(project, FakeProfile("my program"))
            waitUntil("the start does not end") { attempt.notStarted.isNotEmpty() || attempt.sessions.isNotEmpty() }
        }
        assertEquals("No language plugin offers to debug my program any more. The IDE log may say why.", attempt.error)
        assertTrue("the exception is not in the log: $messages", messages.any { "lineBreakpointType is broken" in it })

        // The next applicable provider takes over.
        Disposer.dispose(mask)
        ExtensionTestUtil.maskExtensions(PROVIDERS, listOf(throwing, working), testRootDisposable)
        val session = ignoringErrors { debugWithSession(project) }
        session.stop()
        waitForEnd(session)
        assertEquals(1, working.prepared.get())
        assertEquals(0, throwing.prepared.get())
    }

    @Test
    fun missingAdapterBeforeBuild() {
        val project = openReady()
        val missing = folder.resolve("missing")
        useAdapter(missing)
        assertEquals(
            "The registry key hexana.native.debugger.lldbDap names $missing, which is not an executable file.",
            debugWithoutSession(project).error,
        )
        assertEquals("the program was built", 0, provider.prepared.get())
    }

    @Test
    fun failedBuild() {
        val project = openReady()
        val failure = ExecutionException("main.lang:3: error: no such type <Foo> & {0}")
        provider.prepare = { throw failure }
        assertEquals(failure.message, debugWithoutSession(project).error)
        assertEquals(1, provider.prepared.get())
    }

    @Test
    fun missingProgram() {
        val project = openReady()
        val missing = folder.resolve("missing")
        provider.prepare = { LocalProgram(program(missing)) }
        assertEquals("The program to debug does not exist: $missing", debugWithoutSession(project).error)
    }

    @Test
    fun programNotExecutable() {
        val project = openReady()
        val text = writeSource("text")
        provider.prepare = { LocalProgram(program(text)) }
        assertEquals("The program to debug is not an executable file: $text", debugWithoutSession(project).error)
    }

    @Test
    fun missingWorkingDirectory() {
        val project = openReady()
        val missing = folder.resolve("missing")
        val executable = writeExecutable("program")
        provider.prepare = { LocalProgram(program(executable).withWorkingDirectory(missing)) }
        assertEquals("The working directory does not exist: $missing", debugWithoutSession(project).error)
    }

    /** An open promise would leave the configuration "starting", and the user could not start it again. */
    @Test
    fun failedStart() {
        val project = openReady()
        val adapters = ExtensionPointName<Any>("com.intellij.platform.dap.debugAdapterSupportProvider")
        val type = DebugAdapterSupportProvider::class.java
        val broken = adapters.extensionList.map { original ->
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
                check(!method.name.startsWith("createDebugAdapterDescriptor")) { "the adapter is broken" }
                method.invoke(original, *arguments.orEmpty())
            }
        }
        assertFalse("no DAP adapter is registered", broken.isEmpty())
        val mask = Disposer.newDisposable(testRootDisposable)
        ExtensionTestUtil.maskExtensions(adapters, broken, mask)
        val attempt = debugWithoutSession(project)
        val cause = attempt.notStarted.single().single()
        assertFalse("$cause is an ExecutionException, so this test proves nothing", cause is ExecutionException)
        assertEquals("the adapter is broken", cause.message)
        Disposer.dispose(mask)

        assertDebugWorks(project)
    }

    @Test
    fun cancel() {
        val project = openReady()
        val working = provider.prepare
        var indicator: ProgressIndicator? = null
        provider.prepare = {
            indicator = ProgressManager.getInstance().progressIndicator
            while (true) {
                ProgressManager.checkCanceled()
                Thread.sleep(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        val messages = logged {
            val attempt = debug(project)
            waitUntil("the build does not start") { indicator != null }
            assertEquals("not finished yet", emptyList<Any>(), attempt.notStarted)
            indicator!!.cancel()
            waitUntil("the platform is not told that nothing started") { attempt.notStarted.isNotEmpty() }
            assertNull(attempt.error)
            assertEquals(0, attempt.sessions.size)
        }
        assertFalse("an error was shown: $messages", messages.any { "hexana" in it || "Cancel" in it })

        provider.prepare = working
        assertDebugWorks(project)
    }

    @Test
    fun savesDocuments() {
        val project = openReady()
        val source = writeSource()
        val document = FileDocumentManager.getInstance().getDocument(virtualFile(source))!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText("changed") }
        assertEquals("the text is already on disk, so this test proves nothing", "one", Files.readAllLines(source).first())
        var onDisk: String? = null
        provider.prepare = {
            onDisk = Files.readString(source)
            throw ExecutionException("enough")
        }
        assertEquals("enough", debugWithoutSession(project).error)
        assertEquals("changed", onDisk)
    }

    /** What the contract promises: background thread, no read lock, a progress that can be canceled. */
    @Test
    fun preparesInTheBackground() {
        val project = openReady()
        val problems = mutableListOf<String>()
        provider.prepare = {
            val application = ApplicationManager.getApplication()
            if (application.isDispatchThread) problems += "called on the EDT"
            if (application.isReadAccessAllowed) problems += "called with a read lock"
            if (ProgressManager.getInstance().progressIndicator == null) problems += "called without a progress"
            throw ExecutionException("enough")
        }
        assertEquals("enough", debugWithoutSession(project).error)
        assertEquals(emptyList<String>(), problems)
    }

    /** The rule of the platform that the KDoc of [NativeDebugProvider] tells the authors of language plugins. */
    @Test
    fun profileWithoutStateStartsNothing() {
        val project = openReady()
        provider.prepare = { throw ExecutionException("enough") }
        val profile = FakeProfile(hasState = false)
        val attempt = debug(project, profile)
        waitUntil("the platform does not ask for the state") { profile.stateRequested.get() > 0 }

        // A second click, with a state, gets through. By then the first one would have built too.
        assertEquals("enough", debugWithoutSession(project).error)
        assertEquals(1, provider.prepared.get())
        assertEquals(emptyList<Any>(), attempt.notStarted)
    }

    /** It would start the program a second time, without the debugger. */
    @Test
    fun doesNotExecuteConsumersState() {
        val project = openReady()
        val source = writeSource()
        addBreakpoint(project, source, 1)
        val profile = FakeProfile()
        val session = debugWithSession(project, profile)
        waitForPause(session)
        session.resume()
        waitForEnd(session)
        assertEquals(0, profile.stateExecuted.get())
    }
}
