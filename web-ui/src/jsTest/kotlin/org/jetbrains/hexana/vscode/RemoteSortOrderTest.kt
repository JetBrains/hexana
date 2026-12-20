package org.jetbrains.hexana.vscode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jetbrains.hexana.shared.remote.TableWire
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Sort keys that crossed the wire order rows exactly as the values they stand for do: the table sorts decoded
 * cells with [compareTableValues], the same function the local path sorts the originals with.
 */
class RemoteSortOrderTest {
    /** The key as the webview receives it: encoded, relayed through JavaScript's JSON and decoded. */
    private fun viaWire(value: Any): Any? {
        val key = TableWire.encodeSortKey(value, "<shown>") ?: return null
        val relayed = js("JSON").stringify(js("JSON").parse(key.toString())) as String
        return TableWire.decodeSortKey(Json.parseToJsonElement(relayed).jsonObject)
    }

    private fun assertSameOrder(values: List<Any>) {
        val decoded = values.map { assertIs<Any>(viaWire(it)) }
        for (i in values.indices) {
            for (j in values.indices) {
                assertEquals(
                    compareTableValues(values[i], values[j]).sign,
                    compareTableValues(decoded[i], decoded[j]).sign,
                    "order of ${values[i]} and ${values[j]}",
                )
            }
        }
        val originalOrder = values.indices.sortedWith { a, b -> compareTableValues(values[a], values[b]) }
        val decodedOrder = values.indices.sortedWith { a, b -> compareTableValues(decoded[a], decoded[b]) }
        assertEquals(originalOrder, decodedOrder)
    }

    @Test
    fun intsKeepTheirOrder() = assertSameOrder(listOf(3, -1, 10, 2, Int.MAX_VALUE, Int.MIN_VALUE, 0))

    @Test
    fun longsPastTwoToThe53KeepTheirOrder() {
        val base = 1L shl 53
        assertSameOrder(listOf(base + 2, base + 1, base, -(base + 1), Long.MAX_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE))
    }

    @Test
    fun smallAndLargeLongsOrderAgainstEachOther() = assertSameOrder(listOf(5L, 4_000_000_000L, 7, 3_000_000_000L))

    @Test
    fun doublesKeepTheirOrder() = assertSameOrder(listOf(0.5, -2.25, 1.0e10, 0.0, 3.0))

    @Test
    fun stringsKeepTheirOrder() = assertSameOrder(listOf("b", "a", "B", "ab", ""))

    @Test
    fun aUnsignedLongKeepsItsTypeAndAllItsDigits() {
        val big = ULong.MAX_VALUE
        val back = viaWire(big)
        assertIs<ULong>(back)
        assertEquals(big, back)
        // Whatever order compareTableValues gives ULong values, decoded ones get the same.
        assertSameOrder(listOf(big, 1UL, Long.MAX_VALUE.toULong() + 1UL))
    }

    @Test
    fun aUnsignedIntOrdersAsItsNumber() {
        val back = viaWire(4_000_000_000u)
        assertEquals(4_000_000_000L, (back as Number).toLong())
        assertEquals(
            compareTableValues(4_000_000_000L, 5L).sign,
            compareTableValues(back, viaWire(5)).sign,
        )
    }
}
