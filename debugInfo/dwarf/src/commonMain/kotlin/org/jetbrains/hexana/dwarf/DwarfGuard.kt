package org.jetbrains.hexana.dwarf

import kotlin.coroutines.cancellation.CancellationException

/**
 * The result of [block], or null after [onFailure] when it fails. Debug info may be damaged in any way, so every failure
 * counts: on Kotlin/JS a read past the end is a native error and not an [Exception]. Only a cancel is passed on.
 */
inline fun <T> readDwarfOrNull(onFailure: (Throwable) -> Unit = {}, block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    onFailure(e)
    null
}
