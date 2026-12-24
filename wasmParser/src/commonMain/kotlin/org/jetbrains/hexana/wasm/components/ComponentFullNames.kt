package org.jetbrains.hexana.wasm.components

/**
 * The import name including its `version-suffix` attribute.
 *
 * Binary.md splits a version into the `canonversion` that ends the encoded name and the suffix; their
 * concatenation is the semver version, so `wasi:http/types@0.2` with `.6` is `wasi:http/types@0.2.6`.
 */
val WasmComponentImport.fullName: String get() = importName + version.orEmpty()

/** The export name including its `version-suffix` attribute, see [WasmComponentImport.fullName]. */
val WasmComponentExport.fullName: String get() = exportName + version.orEmpty()

/** The declared import name including its `version-suffix` attribute, see [WasmComponentImport.fullName]. */
val ImportDeclaration.fullName: String get() = importName + versionSuffix.orEmpty()

/** The declared export name including its `version-suffix` attribute, see [WasmComponentImport.fullName]. */
val ExportDeclaration.fullName: String get() = exportName + versionSuffix.orEmpty()

/** The version [fullName] ends with (`0.2.6`), or null when the import has no `version-suffix` attribute. */
val WasmComponentImport.fullVersion: String? get() = version?.let { fullVersion(fullName, it) }

/** The version [fullName] ends with (`0.2.6`), or null when the export has no `version-suffix` attribute. */
val WasmComponentExport.fullVersion: String? get() = version?.let { fullVersion(fullName, it) }

/** A suffix on a name without `@` is invalid; it is then all there is to report as the version. */
private fun fullVersion(fullName: String, versionSuffix: String): String =
    fullName.substringAfterLast('@', missingDelimiterValue = versionSuffix)
