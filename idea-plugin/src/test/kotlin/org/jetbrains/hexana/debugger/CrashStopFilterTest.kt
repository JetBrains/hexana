package org.jetbrains.hexana.debugger

import com.google.gson.JsonParser
import org.jetbrains.hexana.debugger.local.CrashStopFilter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The filter changes the reason of a crash stop and says what crashed. Nothing else that the adapter sends changes. */
class CrashStopFilterTest {
    private val reader = Executors.newSingleThreadExecutor { Thread(it, "CrashStopFilterTest").apply { isDaemon = true } }

    @After
    fun stopReader() {
        reader.shutdownNow()
    }

    private val crash = """
        {"seq":0,"type":"event","event":"stopped",
         "body":{"reason":"exception","description":"signal SIGABRT","text":"größer € 💥",
                 "threadId":36977682,"allThreadsStopped":true}}
    """.trimIndent()
    private val output = """{ "type" : "event", "event":"output", "body":{"category":"stdout","output":"größer € 💥\r\n"} }"""

    private fun frame(body: ByteArray): ByteArray = "Content-Length: ${body.size}\r\n\r\n".toByteArray() + body
    private fun frame(body: String): ByteArray = frame(body.toByteArray())

    private fun filtered(bytes: ByteArray): ByteArray = CrashStopFilter(ByteArrayInputStream(bytes)).readAllBytes()

    private fun assertUnchanged(bytes: ByteArray) = assertArrayEquals(String(bytes), bytes, filtered(bytes))

    /** Splits [bytes] into the bodies of the frames. Fails if a length does not fit. */
    private fun bodies(bytes: ByteArray): List<String> {
        val input = ByteArrayInputStream(bytes)
        val bodies = mutableListOf<String>()
        while (input.available() > 0) {
            val header = ByteArrayOutputStream()
            while (!header.toString().endsWith("\r\n\r\n")) {
                val next = input.read()
                assertTrue("no end of the header $header", next >= 0)
                header.write(next)
            }
            val length = Regex("Content-Length: (\\d+)\r\n").find(header.toString())?.groupValues?.get(1)?.toInt()
                ?: error("no length in $header")
            val body = input.readNBytes(length)
            assertEquals("the body is too short", length, body.size)
            bodies += String(body)
        }
        return bodies
    }

    /** [body] must be [crash] with another reason. */
    private fun assertPause(body: String) {
        val expected = JsonParser.parseString(crash).asJsonObject
        expected["body"].asJsonObject.addProperty("reason", "pause")
        val actual = JsonParser.parseString(body).asJsonObject
        assertEquals(expected, actual)
        assertEquals("36977682", actual["body"].asJsonObject["threadId"].asString)
    }

    /** The `output` event that says [text] in the console. */
    private fun assertSays(text: String, body: String) {
        val expected = """{"seq":0,"type":"event","event":"output","body":{"category":"console","output":"Stopped: $text\n"}}"""
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(body))
    }

    /** [said] and [stop] are what the filter makes of [crash]. */
    private fun assertCrash(said: String, stop: String) {
        assertSays("signal SIGABRT", said)
        assertPause(stop)
    }

    // The rewrite

    @Test
    fun changesOnlyTheReasonOfACrashStop() {
        val result = bodies(filtered(frame(crash)))
        assertEquals(2, result.size)
        assertPause(result[1])
    }

    @Test
    fun saysWhatCrashedBeforeTheStop() {
        val (said, stop) = bodies(filtered(frame(crash)))
        assertCrash(said, stop)
    }

    private fun stopWith(fields: String) = """{"type":"event","event":"stopped","body":{"reason":"exception"$fields}}"""

    @Test
    fun saysTheTextWithoutDescription() {
        for (fields in listOf(""","text":"EXC_BAD_ACCESS"""", ""","description":"","text":"EXC_BAD_ACCESS"""")) {
            val result = bodies(filtered(frame(stopWith(fields))))
            assertEquals(fields, 2, result.size)
            assertSays("EXC_BAD_ACCESS", result[0])
        }
    }

    /** lldb-dap reports the pause that the user asked for in this way. */
    @Test
    fun aPauseIsNotACrash() {
        val result = bodies(filtered(frame(stopWith(""","description":"signal SIGSTOP""""))))
        assertEquals(1, result.size)
        assertEquals("pause", JsonParser.parseString(result[0]).asJsonObject["body"].asJsonObject["reason"].asString)
    }

    @Test
    fun addsNothingWithoutAReason() {
        for (fields in listOf("", ""","description":"","text":" """", ""","description":null,"text":7""")) {
            val result = bodies(filtered(frame(stopWith(fields))))
            assertEquals(fields, 1, result.size)
            assertEquals("pause", JsonParser.parseString(result[0]).asJsonObject["body"].asJsonObject["reason"].asString)
        }
    }

    @Test
    fun otherFramesAroundACrashStopStay() {
        val before = frame(output)
        val after = frame("""{"type":"event","event":"continued"}""") + frame(output)
        val result = filtered(before + frame(crash) + after)
        assertArrayEquals(before, result.copyOfRange(0, before.size))
        assertArrayEquals(after, result.copyOfRange(result.size - after.size, result.size))
        val (said, stop) = bodies(result).drop(1)
        assertCrash(said, stop)
    }

    @Test
    fun changesEachCrashStop() {
        val result = bodies(filtered(frame(crash) + frame(crash)))
        assertEquals(4, result.size)
        result.chunked(2).forEach { (said, stop) -> assertCrash(said, stop) }
    }

    // Nothing else

    @Test
    fun otherMessagesStay() {
        val messages = listOf(
            output,
            """{"type":"event","event":"exited","body":{"exitCode":0}}""",
            """{"type":"event","event":"stopped","body":{"reason":"breakpoint","hitBreakpointIds":[1]}}""",
            """{"type":"event","event":"stopped","body":{"reason":"step","description":"exception"}}""",
            """{"type":"event","event":"stopped","body":{"description":"exception"}}""",
            """{"type":"event","event":"stopped","exception":1}""",
            """{"type":"event","event":"stopped","body":"exception"}""",
            """{"type":"event","event":"stopped","body":{"reason":null,"text":"exception"}}""",
            """{"type":"event","event":"output","body":{"category":"stdout","output":"\"exception\""}}""",
            """{"type":"event","event":"output","body":{"category":"stdout","output":"exception"}}""",
            """{"type":"event","event":"output","body":{"reason":"exception"}}""",
            """{"type":"event","event":{"name":"stopped"},"body":{"reason":"exception"}}""",
            """{"type":"response","command":"stopped","success":true,"body":{"reason":"exception"}}""",
        )
        for (message in messages) assertUnchanged(frame(message))
        assertUnchanged(messages.map(::frame).reduce(ByteArray::plus))
    }

    @Test
    fun bodiesThatAreNotJsonObjectsStay() {
        val bodies = listOf(
            "", "null", "[\"exception\"]", "\"exception\"", "{\"exception\"", "no \"exception\" here", "{} \"exception\"",
        )
        for (body in bodies) assertUnchanged(frame(body))
        val notUtf8 = "{\"event\":\"output\",\"body\":\"exception".toByteArray() + byteArrayOf(-1, -2, 0) + "\"}".toByteArray()
        assertUnchanged(frame(notUtf8))
    }

    @Test
    fun otherHeadersStay() {
        val body = output.toByteArray()
        val type = "Content-Type: application/vscode-jsonrpc; charset=utf-8\r\n"
        val length = "Content-Length: ${body.size}\r\n"
        assertUnchanged("$type$length\r\n".toByteArray() + body + frame(output))
        assertUnchanged("$length$type\r\n".toByteArray() + body + frame(output))
    }

    // Reading

    /** Gives one byte for each call, as a slow pipe can. */
    private class OneByteAtATime(bytes: ByteArray) : InputStream() {
        private val source = ByteArrayInputStream(bytes)
        override fun read(): Int = source.read()
        override fun read(target: ByteArray, offset: Int, length: Int): Int = source.read(target, offset, minOf(length, 1))
    }

    private val mixed: ByteArray by lazy {
        val long = """{"type":"event","event":"output","body":{"output":"${"ä0123456789".repeat(20_000)}"}}"""
        frame(output) + frame(crash) + frame(long) + frame(output)
    }

    private fun assertMixed(result: ByteArray) {
        val expected = bodies(mixed)
        val actual = bodies(result)
        // One more: what crashed.
        assertEquals(expected.size + 1, actual.size)
        assertCrash(actual[1], actual[2])
        assertEquals(listOf(expected[0], expected[2], expected[3]), listOf(actual[0], actual[3], actual[4]))
    }

    @Test
    fun sourceWithOneByteAtATime() = assertMixed(CrashStopFilter(OneByteAtATime(mixed)).readAllBytes())

    @Test
    fun smallTargetBuffers() {
        for (size in listOf(1, 2, 3, 7, 1000)) {
            val filter = CrashStopFilter(ByteArrayInputStream(mixed))
            val result = ByteArrayOutputStream()
            // Two bytes before and after the range, which must stay as they are.
            val target = ByteArray(size + 4) { 42 }
            while (true) {
                val count = filter.read(target, 2, size)
                if (count < 0) break
                assertTrue("$count bytes for $size", count in 1..size)
                result.write(target, 2, count)
                assertEquals(listOf<Byte>(42, 42, 42, 42), listOf(target[0], target[1], target[size + 2], target[size + 3]))
            }
            assertMixed(result.toByteArray())
        }
    }

    @Test
    fun readWithoutBuffer() {
        val filter = CrashStopFilter(ByteArrayInputStream(mixed))
        val result = ByteArrayOutputStream()
        while (true) {
            val next = filter.read()
            if (next < 0) break
            result.write(next)
        }
        assertMixed(result.toByteArray())
    }

    /** Runs [action] on another thread, because a filter that waits for too much would never return. */
    private fun <T> inTime(action: () -> T): T = reader.submit(Callable { action() }).get(10, TimeUnit.SECONDS)

    /** Reads with a large buffer until [enough]. */
    private fun InputStream.readUntil(enough: (ByteArray) -> Boolean): ByteArray = inTime {
        val result = ByteArrayOutputStream()
        val target = ByteArray(8192)
        while (!enough(result.toByteArray())) {
            val count = read(target, 0, target.size)
            if (count < 0) break
            result.write(target, 0, count)
        }
        result.toByteArray()
    }

    private fun InputStream.readSize(size: Int): ByteArray = readUntil { it.size >= size }

    @Test
    fun frameArrivesBeforeTheNextOne() {
        val adapter = PipedOutputStream()
        val filter = CrashStopFilter(PipedInputStream(adapter, 65536))

        adapter.write(frame(output))
        adapter.flush()
        assertArrayEquals(frame(output), filter.readSize(frame(output).size))

        adapter.write(frame(crash))
        adapter.flush()
        val (said, stop) = bodies(filter.readSize(filtered(frame(crash)).size))
        assertCrash(said, stop)
    }

    // End and errors

    @Test
    fun endBetweenFrames() {
        val filter = CrashStopFilter(ByteArrayInputStream(frame(output)))
        assertArrayEquals(frame(output), filter.readAllBytes())
        assertEquals(-1, filter.read())
        assertEquals(-1, filter.read(ByteArray(10), 0, 10))
        assertEquals(-1, CrashStopFilter(ByteArrayInputStream(ByteArray(0))).read())
    }

    @Test
    fun endInsideAFrame() {
        for (frame in listOf(frame(output), frame(crash))) {
            val header = String(frame, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
            for (size in listOf(1, 10, header - 3, header - 1, header, header + 1, frame.size - 1)) {
                val part = frame.copyOf(size)
                assertUnchanged(part)
                assertUnchanged(frame(output) + part)
            }
        }
    }

    @Test
    fun exceptionOfTheSource() {
        val first = ByteArrayInputStream(frame(output))
        val filter = CrashStopFilter(object : InputStream() {
            override fun read(): Int = first.read().also { if (it < 0) throw IOException("broken pipe") }
            override fun read(target: ByteArray, offset: Int, length: Int): Int =
                if (length == 0) 0 else first.read(target, offset, length).also { if (it < 0) throw IOException("broken pipe") }
        })
        assertArrayEquals(frame(output), filter.readSize(frame(output).size))
        assertEquals("broken pipe", assertThrows(IOException::class.java) { filter.read(ByteArray(10), 0, 10) }.message)
    }

    @Test
    fun closeClosesTheSource() {
        var closed = 0
        CrashStopFilter(object : InputStream() {
            override fun read(): Int = -1
            override fun close() {
                closed++
            }
        }).close()
        assertEquals(1, closed)
    }

    // Headers, read as the client's reader of 2026.2 does it

    @Test
    fun aStrayLineBeforeTheLengthIsIgnored() {
        val result = bodies(filtered("warning: x\n".toByteArray() + frame(crash) + frame(crash)))
        assertEquals(4, result.size)
        result.chunked(2).forEach { (said, stop) -> assertCrash(said, stop) }
    }

    /** The source stays open, so a filter that waits for `\r` would hang. */
    @Test
    fun headersWithNewLinesOnly() {
        val adapter = PipedOutputStream()
        val filter = CrashStopFilter(PipedInputStream(adapter, 65536))
        fun lfFrame(body: String) = "Content-Length: ${body.toByteArray().size}\n\n".toByteArray() + body.toByteArray()

        adapter.write(lfFrame(output))
        adapter.flush()
        assertArrayEquals(lfFrame(output), filter.readSize(lfFrame(output).size))

        adapter.write(lfFrame(crash))
        adapter.flush()
        val (said, stop) = bodies(filter.readSize(filtered(frame(crash)).size))
        assertCrash(said, stop)
    }

    /** The client of 2026.2 reports an error and reads on. That of 2026.3 closes the connection, so it must get the header too. */
    @Test
    fun aHeaderWithoutLengthIsHandedOnAndTheFilterGoesOn() {
        for (line in listOf("Content-Type: text", "Content-Length: many", "Content-Length:", "Content-Length: -5", "content-length: 5")) {
            val header = "$line\r\n\r\n".toByteArray()
            val adapter = PipedOutputStream()
            val filter = CrashStopFilter(PipedInputStream(adapter, 65536))

            adapter.write(header)
            adapter.flush()
            assertArrayEquals(line, header, filter.readSize(header.size))

            adapter.write(frame(crash))
            adapter.flush()
            val (said, stop) = bodies(filter.readSize(filtered(frame(crash)).size))
            assertCrash(said, stop)

            adapter.close()
            assertEquals(-1, inTime { filter.read() })
        }
    }

    @Test
    fun aBrokenStreamIsReportedOnce() {
        val warnings = mutableListOf<String>()
        val bad = "Content-Type: text\r\n\r\n".toByteArray()
        val bytes = frame(output) + bad + frame(output) + bad + bad
        assertArrayEquals(bytes, CrashStopFilter(ByteArrayInputStream(bytes)) { warnings += it }.readAllBytes())
        assertEquals(warnings.toString(), 1, warnings.size)
    }

    @Test
    fun aGoodStreamIsNotReported() {
        val warnings = mutableListOf<String>()
        CrashStopFilter(ByteArrayInputStream(frame(output) + frame(crash))) { warnings += it }.readAllBytes()
        assertEquals(emptyList<String>(), warnings)
    }
}
