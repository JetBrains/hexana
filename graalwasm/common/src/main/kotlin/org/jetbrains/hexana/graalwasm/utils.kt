package org.jetbrains.hexana.graalwasm
import org.graalvm.polyglot.Context

/** Sets `polyglotimpl.DisableMultiReleaseCheck` to `true` if it is unset. Call it before a [Context] is created. */
fun disablePolyglotMultiReleaseCheck() {
    val property = "polyglotimpl.DisableMultiReleaseCheck"
    if (System.getProperty(property) == null) System.setProperty(property, "true")
}

fun initWasmContext(): Context {
    disablePolyglotMultiReleaseCheck()
    return Context.newBuilder("wasm")
        .option("engine.WarnInterpreterOnly", "false")
        .build() ?: throw Exception("Failed to initialize context")
}
