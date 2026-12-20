package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `SortKey` of a table cell: what its value is, so the receiving side orders rows as the local one does.
 * Tags: `i` Int/Short/Byte, `l` Long/UInt and `u` ULong (decimal strings, as JSON numbers are doubles),
 * `d` Double/Float, `s` String, `b` Boolean.
 */
class SortKeyTest {
    /** The key as the language server sends it and the webview reads it: through its JSON text. */
    private fun encoded(value: Any?, representation: String = "<shown>"): JsonObject? =
        TableWire.encodeSortKey(value, representation)?.let { Json.parseToJsonElement(it.toString()).jsonObject }

    private fun roundTrip(value: Any?, representation: String = "<shown>"): Any? = TableWire.decodeSortKey(encoded(value, representation))

    private fun JsonObject.tag(): String = getValue("t").jsonPrimitive.content

    private fun JsonObject.raw(): JsonPrimitive = getValue("v").jsonPrimitive

    @Test
    fun anIntIsATaggedNumber() {
        val key = assertNotNull(encoded(42))
        assertEquals("i", key.tag())
        assertEquals(42, key.raw().content.toInt())
        assertTrue(!key.raw().isString, "a number, not a string")
    }

    @Test
    fun aShortAndAByteTravelAsIntegers() {
        assertEquals("i", assertNotNull(encoded(7.toShort())).tag())
        assertEquals("i", assertNotNull(encoded(7.toByte())).tag())
        assertEquals(-3, (roundTrip((-3).toShort()) as Number).toInt())
        assertEquals(-3, (roundTrip((-3).toByte()) as Number).toInt())
    }

    @Test
    fun anIntKeepsItsTypeAndItsExtremes() {
        assertEquals(Int.MAX_VALUE, roundTrip(Int.MAX_VALUE))
        assertEquals(Int.MIN_VALUE, roundTrip(Int.MIN_VALUE))
        assertEquals(0, roundTrip(0))
    }

    @Test
    fun aLongTravelsAsADecimalString() {
        val key = assertNotNull(encoded(Long.MAX_VALUE))
        assertEquals("l", key.tag())
        assertTrue(key.raw().isString)
        assertEquals("9223372036854775807", key.raw().content)
    }

    @Test
    fun aLongBeyondTwoToThe53IsExact() {
        val big = (1L shl 53) + 1
        val back = roundTrip(big)
        assertIs<Long>(back)
        assertEquals(big, back)
        assertEquals(Long.MIN_VALUE, roundTrip(Long.MIN_VALUE))
        assertEquals(Long.MAX_VALUE, roundTrip(Long.MAX_VALUE))
    }

    @Test
    fun aSmallLongStaysALong() {
        val back = roundTrip(5L)
        assertIs<Long>(back)
        assertEquals(5L, back)
    }

    @Test
    fun aUIntTravelsAsALongString() {
        val key = assertNotNull(encoded(4_000_000_000u))
        assertEquals("l", key.tag())
        assertEquals("4000000000", key.raw().content)
        val back = roundTrip(4_000_000_000u)
        assertIs<Long>(back)
        assertEquals(4_000_000_000L, back)
    }

    @Test
    fun aULongPastLongMaxKeepsItsType() {
        val big = ULong.MAX_VALUE
        val key = assertNotNull(encoded(big))
        assertEquals("u", key.tag())
        assertEquals("18446744073709551615", key.raw().content)
        val back = roundTrip(big)
        assertIs<ULong>(back)
        assertEquals(big, back)
        assertEquals((Long.MAX_VALUE.toULong() + 1u), roundTrip(Long.MAX_VALUE.toULong() + 1u))
    }

    @Test
    fun aDoubleIsATaggedNumberAndStaysADouble() {
        val key = assertNotNull(encoded(1.5))
        assertEquals("d", key.tag())
        val back = roundTrip(3.0)
        assertIs<Double>(back, "a whole-valued double must not come back as an integer")
        assertEquals(3.0, back)
        assertEquals(-0.1, roundTrip(-0.1))
    }

    @Test
    fun aFloatTravelsAsADouble() {
        assertEquals("d", assertNotNull(encoded(2.5f)).tag())
        assertEquals(2.5, roundTrip(2.5f))
    }

    @Test
    fun aStringKeyIsTaggedS() {
        val key = assertNotNull(encoded("zeta", representation = "Zeta"))
        assertEquals("s", key.tag())
        assertEquals("zeta", key.raw().content)
        assertEquals("zeta", roundTrip("zeta", representation = "Zeta"))
    }

    @Test
    fun aBooleanKeyIsTaggedB() {
        val key = assertNotNull(encoded(true))
        assertEquals("b", key.tag())
        assertTrue(key.raw().boolean)
        assertEquals(true, roundTrip(true))
        assertEquals(false, roundTrip(false))
    }

    @Test
    fun nullHasNoKey() {
        assertNull(TableWire.encodeSortKey(null, "anything"))
        assertNull(TableWire.decodeSortKey(null))
    }

    @Test
    fun aValueThatIsTheShownTextHasNoKey() {
        assertNull(TableWire.encodeSortKey("main", "main"))
    }

    @Test
    fun aValueDifferentFromTheShownTextHasAKey() {
        assertNotNull(TableWire.encodeSortKey(255, "0xFF"))
        assertNotNull(TableWire.encodeSortKey("main", "main()"))
    }

    @Test
    fun anyOtherTypeIsItsStringForm() {
        val key = assertNotNull(encoded(listOf(1, 2), representation = "pair"))
        assertEquals("s", key.tag())
        assertEquals("[1, 2]", key.raw().content)
    }

    @Test
    fun keysOfEveryTypeSurviveTheirJsonText() {
        val values = listOf<Any>(1, 40_000L, (1L shl 60) + 7, ULong.MAX_VALUE, 0.25, "text", false)
        for (value in values) {
            val back = roundTrip(value)
            assertEquals(value, back, "round trip of $value")
        }
    }
}
