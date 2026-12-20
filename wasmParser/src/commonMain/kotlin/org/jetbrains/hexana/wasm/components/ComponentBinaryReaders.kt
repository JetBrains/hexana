package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeString

/**
 * Reads `<T>?` (component-model Binary.md): `0x00` → `null`, `0x01` → [read].
 * Any other byte throws [WasmParseException] naming [what] and the byte's offset.
 */
internal inline fun <T> CommonByteBuffer.readOptional(what: String, read: CommonByteBuffer.() -> T): T? {
    val offset = position()
    return when (val flag = get()) {
        0x00.toByte() -> null
        0x01.toByte() -> read()
        else -> throw WasmParseException(
            "Invalid option byte 0x${flag.hex()} for $what at offset 0x${offset.toString(16)}",
        )
    }
}

/** Reads a `0x00`/`0x01` flag byte (`async?`, `sh?`, `cancel?`); any other byte throws [WasmParseException]. */
internal fun CommonByteBuffer.readFlag(what: String): Boolean {
    val offset = position()
    return when (val flag = get()) {
        0x00.toByte() -> false
        0x01.toByte() -> true
        else -> throw WasmParseException(
            "Invalid $what byte 0x${flag.hex()} at offset 0x${offset.toString(16)}",
        )
    }
}

internal fun Byte.hex(): String = toInt().and(0xff).toString(16).padStart(2, '0')

/**
 * A decoded `nameattributes` (Binary.md): the extern [name] plus the optional attributes
 * `implements` 🏷️, `version-suffix` and `external-id` 🔗.
 */
class ComponentExternName(
    val name: String,
    val implements: String? = null,
    val versionSuffix: String? = null,
    val externalId: String? = null,
)

/**
 * Reads `nameattributes`: `0x00 len en` and `0x01 len en` are a plain name, `0x02 len en vec(<attribute>)`
 * adds attributes (`0x00` implements, `0x01` version-suffix, `0x02` external-id; the last duplicate wins).
 * An unknown discriminator or attribute throws [WasmParseException].
 */
fun CommonByteBuffer.componentExternName(): ComponentExternName {
    val offset = position()
    return when (val discriminator = get()) {
        0x00.toByte(), 0x01.toByte() -> ComponentExternName(consumeString())
        0x02.toByte() -> {
            val name = consumeString()
            var implements: String? = null
            var versionSuffix: String? = null
            var externalId: String? = null
            consumeArray {
                val attributeOffset = position()
                when (val attribute = get()) {
                    0x00.toByte() -> implements = consumeString()
                    0x01.toByte() -> versionSuffix = consumeString()
                    0x02.toByte() -> externalId = consumeString()
                    else -> throw WasmParseException(
                        "Unknown name attribute 0x${attribute.hex()} at offset 0x${attributeOffset.toString(16)}",
                    )
                }
            }
            ComponentExternName(name, implements, versionSuffix, externalId)
        }
        else -> throw WasmParseException(
            "Unknown name discriminator 0x${discriminator.hex()} at offset 0x${offset.toString(16)}",
        )
    }
}
