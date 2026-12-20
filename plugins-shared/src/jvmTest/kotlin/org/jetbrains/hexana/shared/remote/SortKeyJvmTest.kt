package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The encoder runs on the JVM (the language server), where a whole-valued Double is still a Double. On Kotlin/JS
 * `3.0 is Int` is true, so this assertion cannot live in commonTest.
 */
class SortKeyJvmTest {
    @Test
    fun aWholeValuedDoubleIsTaggedAsADouble() {
        val key = assertIs<Any>(TableWire.encodeSortKey(3.0, "3.00"))
        val json = Json.parseToJsonElement(key.toString()).jsonObject
        assertEquals("d", json.getValue("t").jsonPrimitive.content)
        // JSON writes 3.0 as 3 once it crosses a JavaScript relay, so the tag, not the text, carries the type.
        val back = TableWire.decodeSortKey(Json.parseToJsonElement("""{"t":"d","v":3}""").jsonObject)
        assertIs<Double>(back)
        assertEquals(3.0, back)
    }

    @Test
    fun aWholeValuedFloatIsTaggedAsADouble() {
        val key = assertIs<Any>(TableWire.encodeSortKey(2.0f, "2"))
        assertEquals("d", Json.parseToJsonElement(key.toString()).jsonObject.getValue("t").jsonPrimitive.content)
    }
}
