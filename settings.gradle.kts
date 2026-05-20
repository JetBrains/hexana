val testIdeType = gradle.startParameter.projectProperties["testIdeType"]
val testIdeVersion = gradle.startParameter.projectProperties["testIdeVersion"]
val testSinceBuild = gradle.startParameter.projectProperties["testSinceBuild"]

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
}

dependencyResolutionManagement {
    versionCatalogs {
        create("ideLibs") {
            from(files("gradle/intellij-platform.versions.toml"))

            testIdeType?.let { version("defaultIdeType", it) }
            testIdeVersion?.let { version("defaultIdeVersion", it) }
            testSinceBuild?.let { version("defaultSinceBuild", it) }
        }
    }
}

rootProject.name = "hexana"

include("binaryProvider")
include("wasmParser")
include("encdec")
include("plugins-shared")
include("mcp:core")
include("mcp:server")
include("mcp:tools-generator")
include("idea-plugin")
include("graalwasm:wasmprinter")
include("graalwasm:wat2wasm")
include("graalwasm:common")
include("analytics")
include("vscode-plugin:webview")
include("vscode-plugin:extension-lib")
include("ui-driver-tests")

// Stub modules: referenced by hexana-teamcity-configuration's Verification.kt
// but not yet implemented. Each carries a no-op `allTests`/`test` task so the
// CI verification suite does not fail at task resolution. Replace with real
// modules as the extraction progresses.
include("debugInfo:dwarf")
include("disassembly:capstone-wasm")
include("disassembly:core")
include("disassembly:llvm-objdump")
include("hexanaDocument")
include("jvm-jit")
include("parsing:common")
include("parsing:elf")
include("parsing:javaBytecode")
include("parsing:macho")
include("parsing:pe")
include("parsing:zip")
include("mcp:vscode-server")
