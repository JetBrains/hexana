package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProviderType
import org.jetbrains.hexana.providers.WasmBinaryProviderSelector
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import kotlin.coroutines.cancellation.CancellationException

/** Well-known WASI namespace prefixes that are provided by the runtime. */
private val RUNTIME_PREFIXES = listOf("wasi:")

/**
 * Returns `true` when [name] is a well-known WASI import that the
 * Wasm runtime provides natively (e.g. `wasi:cli/run@0.2.3`).
 */
fun isRuntimeImport(name: String): Boolean =
    RUNTIME_PREFIXES.any { name.startsWith(it) }

/**
 * Collects the distinct import names from a Wasm component binary.
 * Returns an empty list when the binary is not a valid component.
 */
fun componentImportNames(wasmBytes: ByteArray): List<String> {
    if (WasmBinaryProviderSelector.select(wasmBytes.toCommonByteBuffer()) != BinaryProviderType.WasmComponent) {
        return emptyList()
    }
    val provider = WasmComponentBinaryProvider(wasmBytes.toCommonByteBuffer())
    if (!provider.canProvideWasmModule()) return emptyList()
    return provider.imports.map { it.importName }.distinct()
}

/**
 * Collects the distinct export names from a Wasm component binary.
 * Returns an empty list when the binary is not a valid component.
 */
fun componentExportNames(wasmBytes: ByteArray): List<String> {
    if (WasmBinaryProviderSelector.select(wasmBytes.toCommonByteBuffer()) != BinaryProviderType.WasmComponent) {
        return emptyList()
    }
    val provider = WasmComponentBinaryProvider(wasmBytes.toCommonByteBuffer())
    if (!provider.canProvideWasmModule()) return emptyList()
    return provider.exports.map { it.exportName }.distinct()
}

/** Import and export names of a component that was read completely. */
class ComponentNames(val imports: List<String>, val exports: List<String>)

/**
 * The distinct import and export names of the component in [buffer], or `null` when [buffer] holds no component, a
 * section is cut off, or any part of the lists cannot be read.
 */
fun readCompleteComponentNames(buffer: CommonByteBuffer): ComponentNames? = try {
    val provider = WasmComponentBinaryProvider(buffer)
    if (!provider.canProvideWasmModule() || provider.hasTruncatedSections) {
        null
    } else {
        ComponentNames(
            imports = provider.imports.map { it.importName }.distinct(),
            exports = provider.exports.map { it.exportName }.distinct(),
        )
    }
} catch (e: Throwable) {
    // Not only Exception: on JS, a read past the end is a native RangeError, a Throwable that is no Kotlin Exception.
    if (e is CancellationException || e is Error) throw e
    null
}

/**
 * Splits a versioned WIT name (e.g. `component:foo/bar@0.1.0`) into the
 * base name (`component:foo/bar`) and the version part (`0.1.0`).
 *
 * When no `@` is present the full name is returned as the base and the
 * version string is empty.
 */
fun splitNameAndVersion(name: String): Pair<String, String> =
    Pair(name.substringBeforeLast("@"), name.substringAfterLast("@", ""))

/**
 * Determines the [BinaryProviderType] for the given raw Wasm bytes.
 */
fun detectBinaryType(wasmBytes: ByteArray): BinaryProviderType =
    WasmBinaryProviderSelector.select(wasmBytes.toCommonByteBuffer())
