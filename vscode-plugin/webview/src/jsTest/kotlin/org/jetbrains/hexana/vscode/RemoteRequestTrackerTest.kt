package org.jetbrains.hexana.vscode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Every `remote-request` the webview posts is completed exactly once, whatever the host or the clock does. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRequestTrackerTest {
    private class Post(val requestId: String, val method: String, val params: JsonObject)

    private val posts = mutableListOf<Post>()
    private val tracker = RemoteRequestTracker(post = { id, method, params -> posts += Post(id, method, params) }, timeoutMs = 1_000)
    private val none = JsonObject(emptyMap())

    private fun ok(requestId: String, value: String): RemoteHostEvent.Response =
        RemoteHostEvent.Response(requestId, JsonPrimitive(value), null)

    /** Starts a request without letting its failure fail the test scope; the outcome is read with `await`. */
    private fun TestScope.start(method: String = RemoteMethods.TABS, params: JsonObject = none) =
        async { runCatching<JsonElement> { tracker.request(method, params) } }

    @Test
    fun aRequestIsPostedOnceWithItsMethodAndParams() = runTest {
        val params = buildJsonObject { put("placeholderId", "0:Symbols") }
        val outcome = start(RemoteMethods.TAB, params)
        runCurrent()

        assertEquals(1, posts.size)
        assertEquals(RemoteMethods.TAB, posts.single().method)
        assertEquals(params, posts.single().params)
        assertEquals(1, tracker.pendingCount)
        tracker.onResponse(ok(posts.single().requestId, "done"))
        outcome.await()
    }

    @Test
    fun requestsGetDistinctIds() = runTest {
        val first = start()
        val second = start()
        runCurrent()

        assertEquals(2, posts.size)
        assertTrue(posts[0].requestId != posts[1].requestId)
        assertEquals(2, tracker.pendingCount)
        tracker.failAll("closed", "done")
        first.await()
        second.await()
    }

    @Test
    fun aResponseCompletesItsRequestWithTheResult() = runTest {
        val outcome = start()
        runCurrent()
        tracker.onResponse(ok(posts.single().requestId, "answer"))

        assertEquals(JsonPrimitive("answer"), outcome.await().getOrThrow())
        assertEquals(0, tracker.pendingCount)
    }

    @Test
    fun anErrorResponseFailsWithItsKindAndMessage() = runTest {
        val outcome = start()
        runCurrent()
        tracker.onResponse(RemoteHostEvent.Response(posts.single().requestId, null, RemoteError("tabFailed", "boom")))

        val failure = assertIs<RemoteRequestException>(outcome.await().exceptionOrNull())
        assertEquals("tabFailed", failure.kind)
        assertEquals("boom", failure.message)
        assertEquals(0, tracker.pendingCount)
    }

    @Test
    fun responsesRouteToTheirOwnRequestInAnyOrder() = runTest {
        val first = start()
        val second = start()
        runCurrent()
        val (firstId, secondId) = posts.map { it.requestId }

        tracker.onResponse(ok(secondId, "second"))
        tracker.onResponse(ok(firstId, "first"))

        assertEquals(JsonPrimitive("first"), first.await().getOrThrow())
        assertEquals(JsonPrimitive("second"), second.await().getOrThrow())
    }

    @Test
    fun aSecondResponseForTheSameRequestIsIgnored() = runTest {
        val outcome = start()
        runCurrent()
        val id = posts.single().requestId
        tracker.onResponse(ok(id, "first"))
        tracker.onResponse(ok(id, "second"))
        tracker.onResponse(RemoteHostEvent.Response(id, null, RemoteError("late", "late")))

        assertEquals(JsonPrimitive("first"), outcome.await().getOrThrow())
        assertEquals(0, tracker.pendingCount)
    }

    @Test
    fun aResponseForAnUnknownRequestIsIgnored() = runTest {
        val outcome = start()
        runCurrent()
        tracker.onResponse(ok("nobody", "stray"))

        assertEquals(1, tracker.pendingCount)
        tracker.onResponse(ok(posts.single().requestId, "mine"))
        assertEquals(JsonPrimitive("mine"), outcome.await().getOrThrow())
    }

    @Test
    fun aRequestWithoutAnAnswerFailsWithTimeoutAfterTheLimit() = runTest {
        val outcome = start()
        runCurrent()

        advanceTimeBy(999)
        assertEquals(1, tracker.pendingCount)
        advanceTimeBy(2)
        runCurrent()

        val failure = assertIs<RemoteRequestException>(outcome.await().exceptionOrNull())
        assertEquals("timeout", failure.kind)
        assertEquals(0, tracker.pendingCount)
    }

    @Test
    fun aResponseAfterTheTimeoutChangesNothing() = runTest {
        val outcome = start()
        runCurrent()
        val id = posts.single().requestId
        advanceTimeBy(1_500)
        runCurrent()
        val failure = assertIs<RemoteRequestException>(outcome.await().exceptionOrNull())

        tracker.onResponse(ok(id, "too late"))

        assertEquals("timeout", failure.kind)
        assertEquals(0, tracker.pendingCount)
        assertEquals(1, posts.size, "no repost")
    }

    @Test
    fun aResponseInTimeCancelsTheTimeout() = runTest {
        val outcome = start()
        runCurrent()
        advanceTimeBy(500)
        tracker.onResponse(ok(posts.single().requestId, "in time"))
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(JsonPrimitive("in time"), outcome.await().getOrThrow())
    }

    @Test
    fun failAllCompletesEveryPendingRequestOnceWithItsError() = runTest {
        val first = start()
        val second = start(RemoteMethods.STRUCTURE)
        runCurrent()
        val id = posts.first().requestId

        tracker.failAll("fileChanged", "the file changed")
        tracker.onResponse(ok(id, "after"))
        advanceTimeBy(5_000)
        runCurrent()

        for (outcome in listOf(first, second)) {
            val failure = assertIs<RemoteRequestException>(outcome.await().exceptionOrNull())
            assertEquals("fileChanged", failure.kind)
            assertEquals("the file changed", failure.message)
        }
        assertEquals(0, tracker.pendingCount)
    }

    @Test
    fun aCancelledCallerLeavesNothingPending() = runTest {
        val job = launch { runCatching { tracker.request(RemoteMethods.TABS, none) } }
        runCurrent()
        assertEquals(1, tracker.pendingCount)

        job.cancel()
        runCurrent()

        assertEquals(0, tracker.pendingCount)
        tracker.onResponse(ok(posts.single().requestId, "ignored"))
    }
}
