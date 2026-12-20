package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.wasm.sections.WasmLimits

/**
 * WAT text of a memory or table limits clause: `[i64] min [max] [shared] [(pagesize 0xN)]`.
 *
 * Follows the core 3.0 text grammar `memtype ::= addrtype? limits shared?` and the custom-page-sizes proposal, with
 * the token order and the hex page-size spelling of `wasm-tools print`. `min` and `max` are unsigned decimals, so an
 * i64 bound at or above 2^63 (stored as raw Long bits) prints as its u64 value. For i32 limits without the shared
 * flag or a page size the text is the plain `min [max]` form.
 */
fun watLimitsText(limits: WasmLimits<*>): String = buildString {
    if (limits.is64) append("i64 ")
    append(unsignedLimitText(limits.min))
    limits.max?.let { append(' ').append(unsignedLimitText(it)) }
    if (limits.isShared) append(" shared")
    limits.pageSizeLog2?.let { append(" (pagesize ").append(watPageSizeText(it)).append(')') }
}

/** The page size `1 shl [pageSizeLog2]` in the `0x` hex spelling `wasm-tools print` uses. */
internal fun watPageSizeText(pageSizeLog2: Int): String = "0x" + (1L shl pageSizeLog2).toString(16)

/** A limits bound as an unsigned decimal; i64 bounds are raw u64 bits, i32 bounds are u32 values held in a Long. */
internal fun unsignedLimitText(value: Any?): String = when (value) {
    is Long -> value.toULong().toString()
    else -> value.toString()
}
