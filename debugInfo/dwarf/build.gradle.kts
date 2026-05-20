// Stub module. Referenced by hexana-teamcity-configuration's Verification.kt
// before the real module exists. Remove this file once dwarf debug-info
// parsing is implemented.
plugins {
    base
}

tasks.register("allTests") {
    description = "No-op stub so CI's :debugInfo:dwarf:allTests resolves."
}
