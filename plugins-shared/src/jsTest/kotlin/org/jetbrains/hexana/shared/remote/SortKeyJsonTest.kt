package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The extension host relays the server's JSON as JavaScript objects, so every key crosses
 * `JSON.parse` / `JSON.stringify`, which turns numbers into doubles. These tests send the encoded key through that path.
 */
class SortKeyJsonTest {
    /** The key as the webview sees it after the host relay. */
    private fun relayed(value: Any?, representation: String = "<shown>"): JsonObject? {
        val key = TableWire.encodeSortKey(value, representation) ?: return null
        val viaJs = js("JSON").parse(key.toString())
        val text = js("JSON").stringify(viaJs) as String
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun roundTrip(value: Any?): Any? = TableWire.decodeSortKey(relayed(value))

    @Test
    fun aLongPastTwoToThe53IsExactAfterTheRelay() {
        val big = (1L shl 53) + 1
        val back = roundTrip(big)
        assertIs<Long>(back)
        assertEquals(big, back)
        assertEquals(Long.MAX_VALUE, roundTrip(Long.MAX_VALUE))
        assertEquals(Long.MIN_VALUE, roundTrip(Long.MIN_VALUE))
    }

    @Test
    fun aULongPastLongMaxIsExactAfterTheRelay() {
        val back = roundTrip(ULong.MAX_VALUE)
        assertIs<ULong>(back)
        assertEquals(ULong.MAX_VALUE, back)
        assertEquals(Long.MAX_VALUE.toULong() + 2u, roundTrip(Long.MAX_VALUE.toULong() + 2u))
    }

    @Test
    fun aUIntBecomesALongAfterTheRelay() {
        assertEquals(4_294_967_295L, roundTrip(UInt.MAX_VALUE))
    }

    /**
     * The encoder runs only on the JVM, where a whole-valued Double is tagged `d` (pinned in jvmTest `SortKeyJvmTest`).
     * On Kotlin/JS `3.0 is Int` is true, so here only the decode direction and the order are asserted: a `d` key that
     * crossed the relay, even with a whole value written as `3`, decodes to a Double and orders as a number.
     */
    @Test
    fun aDoubleKeyDecodesToADoubleAfterTheRelay() {
        fun relayedDoubleKey(json: String): JsonObject {
            val text = js("JSON").stringify(js("JSON").parse(json)) as String
            return Json.parseToJsonElement(text).jsonObject
        }
        val whole = TableWire.decodeSortKey(relayedDoubleKey("""{"t":"d","v":3.0}"""))
        assertIs<Double>(whole)
        assertEquals(3.0, whole)
        val half = TableWire.decodeSortKey(relayedDoubleKey("""{"t":"d","v":-0.5}"""))
        assertEquals(-0.5, half)
        val huge = TableWire.decodeSortKey(relayedDoubleKey("""{"t":"d","v":1e300}"""))
        assertEquals(1.0e300, huge)
        val ordered = listOf(huge, whole, half).sortedBy { (it as Double) }
        assertEquals(listOf<Any?>(-0.5, 3.0, 1.0e300), ordered)
        assertEquals(-0.5, roundTrip(-0.5))
    }

    @Test
    fun intsStringsAndBooleansSurviveTheRelay() {
        assertEquals(Int.MIN_VALUE, roundTrip(Int.MIN_VALUE))
        assertEquals(Int.MAX_VALUE, roundTrip(Int.MAX_VALUE))
        assertEquals("tab\tand \"quotes\" \u00e9", roundTrip("tab\tand \"quotes\" \u00e9"))
        assertEquals(true, roundTrip(true))
        assertEquals(false, roundTrip(false))
    }

    @Test
    fun noKeyStaysNoKey() {
        assertNull(relayed(null))
        assertNull(TableWire.decodeSortKey(null))
    }
}
