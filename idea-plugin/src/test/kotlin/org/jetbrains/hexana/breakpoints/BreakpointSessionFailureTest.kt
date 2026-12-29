package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.BreakpointMaterializer
import org.jetbrains.hexana.shared.MaterializationResult
import org.jetbrains.hexana.shared.MaterializationState
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

/**
 * A failure while the coordinator prepares the breakpoints must not use up the time limit of the start. The limit of each
 * session here is longer than the time the test waits for it, so a session that waits for the limit fails the test.
 */
class BreakpointSessionFailureTest : BasePlatformTestCase() {

    private val identity = BinaryIdentity(contentSha256 = "session-failure-test", elfBuildId = null)
    private val oldIdentity = BinaryIdentity(contentSha256 = "session-failure-test-old", elfBuildId = null)
    private val coordinator get() = project.service<BreakpointMaterializationCoordinator>()
    private val registry get() = BinaryBreakpointRegistry.getInstance(project)

    override fun setUp() {
        super.setUp()
        registry.loadState(BinaryBreakpointRegistryState())
    }

    override fun tearDown() {
        try {
            coordinator.sessionEnded(SESSION)
            registry.loadState(BinaryBreakpointRegistryState())
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testDamagedNameSection_doesNotAffectBreakpointsOfThisBuild() {
        val provider = WasmBinaryProvider(MODULE_WITH_DAMAGED_NAMES.toCommonByteBuffer())
        try {
            provider.nameSection
            fail("The name section has to be unreadable for this test")
        } catch (_: Exception) {
        }

        val old = addBreakpoint(oldIdentity)
        val current = addBreakpoint(identity)
        assertTrue(startSession(WasmAnchorRehomer(provider)).getOrThrow())
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[current]?.state)
        assertFalse(old in coordinator.states.value)
        assertTrue("the old breakpoint is marked", registry.breakpoints.value.single { it.id == old }.stale)
    }

    fun testFailedSession_endsTheWaitWithAnException() {
        addBreakpoint(oldIdentity)
        val rehomer = object : AnchorRehomer {
            override fun rehome(anchor: BinaryAnchor): BinaryAnchor = throw StackOverflowError("test")
        }
        assertInstanceOf(startSession(rehomer).exceptionOrNull(), IllegalStateException::class.java)
    }

    private fun addBreakpoint(identity: BinaryIdentity): String =
        registry.add(identity, BinaryAnchor.Wasm(funcIdx = 0, byteOffset = 0x10, funcName = "f", instrOrdinal = 0), PATH).id

    /** The exception is caught in the task, because the test framework replaces one that leaves a pooled thread. */
    private fun startSession(rehomer: AnchorRehomer): Result<Boolean> {
        val session = MaterializationSession(SESSION, identity, launchedPath = PATH, materializer = AcceptingDebugger, rehomer = rehomer)
        return ApplicationManager.getApplication()
            .executeOnPooledThread(Callable {
                runCatching { coordinator.sessionStartedAndAwaitInitialPush(session, timeoutMs = 60_000) }
            })
            .get(10, TimeUnit.SECONDS)
    }

    private object AcceptingDebugger : BreakpointMaterializer {
        override val runtimeName = "test"
        override suspend fun materialize(bp: BinaryBreakpoint, report: (MaterializationResult) -> Unit) =
            report(MaterializationResult.Verified)

        override suspend fun dematerialize(bp: BinaryBreakpoint) = Unit
    }

    private companion object {
        const val SESSION = "session-failure-test"
        const val PATH = "/session-failure-test/module.wasm"

        /** An empty module with a `name` section whose function names claim five entries and then end. */
        val MODULE_WITH_DAMAGED_NAMES = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x00, 0x08, 0x04, 0x6E, 0x61, 0x6D, 0x65, 0x01, 0x01, 0x05,
        )
    }
}
