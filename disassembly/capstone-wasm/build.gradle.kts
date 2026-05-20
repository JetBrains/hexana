// Stub module. Referenced by hexana-teamcity-configuration's Verification.kt
// before the real module exists. Remove this file once the module is implemented.
plugins {
    base
}

tasks.register("allTests") {
    description = "No-op stub so CI's :disassembly:capstone-wasm:allTests resolves."
}
