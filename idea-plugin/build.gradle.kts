import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.jetbrains.changelog.Changelog
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.PublishPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask
import org.jetbrains.intellij.platform.gradle.tasks.SignPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.aware.SplitModeAware
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    id("java")
    idea
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.intellij.platform)
    alias(libs.plugins.changelog)
    // Compose compiler plugin from version catalog
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

// Mark `src/main/gen` (generated WIT PSI + generated HexanaToolset.kt) as generated so IntelliJ
// dims those files, keeps them out of default Find-in-Path scope, and warns on hand edits.
idea {
    module {
        generatedSourceDirs.add(file("src/main/gen"))
    }
}

apply(from = project.file("gradle/mcp-token-counter.gradle.kts"))

group = "org.jetbrains.hexana"

val baseVersion = project.property("pluginVersion") as String
val hexanaBuild = project.property("hexanaBuild")
val hexanaPublishPluginArchiveFile =
    providers.gradleProperty("hexanaPublishPluginArchiveFile").orNull?.takeIf { it.isNotBlank() }
val hexanaPublishChannel = providers.gradleProperty("hexanaPublishChannel").orNull?.takeIf { it.isNotBlank() }
val defaultIdeaType = ideLibs.versions.defaultIdeType.map(IntelliJPlatformType::valueOf)
// Checks binary compatibility with the default and the next IDE only; see the verifyPlugin section at the end.
val verifyCompatibilityOnly = providers.gradleProperty("verifyCompatibilityOnly").isPresent
version = when (hexanaBuild) {
    "release" -> {
        baseVersion
    }
    "nightly" -> {
        val buildNumber = project.findProperty("hexanaNightlyBuildNumber") as String
        "$baseVersion.$buildNumber-nightly"
    }
    else -> {
        "$baseVersion-SNAPSHOT"
    }
}

if (hexanaBuild == "nightly" || hexanaBuild == "release") {
    // set TeamCity build number to the published plugin version
    println("##teamcity[buildNumber '${version}']")
}

repositories {
    intellijPlatform {
        defaultRepositories()
        marketplace()
    }
}

// Configure IntelliJ Platform Gradle Plugin
// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    intellijPlatform {
        create(defaultIdeaType, ideLibs.versions.defaultIdeVersion) {
            useInstaller = false
        }
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Plugin.JavaScript)
        testBundledPlugins("JavaScript", "com.intellij.css", "com.intellij.modules.json")

        bundledPlugins("com.intellij.mcpServer")
        // SM test-runner console (SMTestRunnerConnectionUtil, SMTRunnerConsoleProperties,
        // AbstractRerunFailedTestsAction) lives in the testRunner plugin's content modules,
        // which are not on the default compile classpath.
        bundledModules("intellij.platform.smRunner", "intellij.platform.testRunner")
        // The platform's client for the Debug Adapter Protocol. Only src/native-debug may use it.
        bundledModules("intellij.platform.dap")
        // Java / Maven / Gradle / JavaScript ship only in IntelliJ IDEA. Other IDEs (CLion,
        // RustRover via -PtestIdeType) don't bundle them, and `bundledPlugins` has no
        // "optional" form — requesting them there fails intellijPlatformRuntimeClasspath
        // resolution. The matching integration sources are excluded from compilation below,
        // and plugin.xml keeps these as optional <depends> so the plugin still loads without
        // them. com.intellij.java is only a transitive prerequisite of the Maven/Gradle plugins.
        if (defaultIdeaType.get() == IntelliJPlatformType.IntellijIdea) {
            bundledPlugins("JavaScript", "com.intellij.java", "org.jetbrains.idea.maven", "com.intellij.gradle")
        }

        // TODO: whenever composeUI() will be updated, we can safely remove direct dependencies to desktop runtime
        // (the explicit Compose Desktop dependencies below exist only as a workaround until then)
        composeUI()
        zipSigner()
    }

    implementation(project(":analytics:api"))
    implementation(project(":analytics"))
    implementation(project(":encdec"))
    implementation(project(":wasmParser"))
    implementation(project(":parsing:javaBytecode"))
    implementation(project(":parsing:dex"))
    implementation(project(":parsing:zip"))
    implementation(project(":parsing:tar"))
    implementation(project(":jvm-jit"))
    implementation(project(":jvm-jit-jmh"))
    // Capstone-WASM is the project's default disassembler; the JIT-view
    // tab renders the native bytes for each BCI inline through it.
    implementation(project(":disassembly:core"))
    implementation(project(":disassembly:capstone-wasm"))
    implementation(project(":disassembly:llvm-objdump"))
    implementation(project(":hexanaDocument"))
    implementation(project(":binaryProvider"))
    implementation(project(":plugins-shared"))
    implementation(project(":mcp:core"))
    // Script tabs run through the shared sandboxed scripting runtime.
    implementation(project(":mcp:scripting"))
    implementation(project(":graalwasm:wasmprinter"))
    implementation(project(":graalwasm:common"))
    implementation(project(":graalwasm:wat2wasm"))
    implementation(libs.kotlin.reflect)
    compileOnly(libs.kotlinx.serialization.json)
    implementation(libs.bundles.graalvm)
    implementation(libs.bundles.graalvm.js)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.ktor.client.cio.jvm)
    implementation(libs.ktor.client.websockets.jvm)

    // Workaround until composeUI() brings the desktop runtime itself; see the TODO next to composeUI() above.
    compileOnly(compose.desktop.currentOs)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.serialization.json)
    testRuntimeOnly(libs.bundles.graalvm)
    implementation(libs.gson)
}

changelog {
    version = baseVersion
    headerParserRegex = """(\d+[\.\d+]*)""".trimMargin().toRegex()
}

intellijPlatform {
    projectName = "hexana"

    publishing {
        token = providers.gradleProperty("publishToken")
        if (hexanaPublishChannel != null) {
            channels = listOf(hexanaPublishChannel)
        } else if (hexanaBuild == "nightly") {
            channels = listOf("nightly")
        }
    }

    pluginConfiguration {
        if (verifyCompatibilityOnly) {
            // The Verifier refuses the long dash of the public name.
            name = "Hexana - WebAssembly & Binary Inspector"
        }
        ideaVersion {
            sinceBuild = ideLibs.versions.defaultSinceBuild.get()
        }
    }

    pluginVerification {
        if (verifyCompatibilityOnly) {
            failureLevel = listOf(
                VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
                VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
                VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
            )
        }
        ides {
            create(defaultIdeaType, ideLibs.versions.defaultIdeVersion) {
                useInstaller = false
            }
            create(defaultIdeaType, ideLibs.versions.nextIdeVersion) {
                useInstaller = false
            }
            if (verifyCompatibilityOnly) return@ides
            // Cross-IDE checks for the "installable in any JetBrains IDE" goal: these IDEs
            // lack the Java/Maven/Gradle/JS plugins, so the verifier confirms the core loads
            // and no extension references a missing (Java-only) EP. Explicit entries — not
            // recommended(), which can silently resolve zero IDEs. ~2 GB download each; intended
            // for a dedicated CI compatibility slice rather than every local build.
            create(IntelliJPlatformType.CLion, ideLibs.versions.defaultIdeVersion)
            create(IntelliJPlatformType.WebStorm, ideLibs.versions.defaultIdeVersion)
            create(IntelliJPlatformType.PyCharmProfessional, ideLibs.versions.defaultIdeVersion)
        }
    }
}

tasks {
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }

    withType<Test> {
        jvmArgs("-Dpolyglotimpl.DisableMultiReleaseCheck=true")
        classpath = classpath.filter { it.extension != "pom" }
    }
    // Enable remote debugger attach for runIde and debug against intellij sources.
    withType<org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask>().configureEach {
        //jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=*:5007")
        jvmArgs("-Xmx8g", "-XX:HeapDumpPath=/tmp")
    }

    // When targeting an IDE other than IntelliJ IDEA (e.g. -PtestIdeType=CLion / RustRover),
    // the Java / Maven / Gradle / JavaScript plugins are not on the classpath (see
    // bundledPlugins above), so every source that compiles against them must be excluded.
    // All such code is consolidated into these packages/files; they are reached from core only
    // through optional <depends> (maven/gradle/js) and the `symbolNavigator` extension point
    // (javaLang/JavaSymbolNavigator), so the plugin still loads and degrades gracefully.
    // The whole javaLang package is Java-gated; the platform-only types that core needs were
    // moved out to chicory/ (ChicoryAotRegistry) and wasmcache/ (WasmBinaryDataCacheService).
    // NOTE: any NEW source touching a Java/Maven/Gradle/JS plugin API must live under one of
    // these, or the CLion/RustRover build will break.
    if (defaultIdeaType.get() != IntelliJPlatformType.IntellijIdea) {
        named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
            exclude(
                "**/hexana/javaLang/**",
                "**/hexana/maven/**",
                "**/hexana/gradle/**",
                "**/hexana/javascript/WasmFrameworkIndexingHandler.kt",
                "**/hexana/jit/JitviewRunConfigurationExtension.kt",
            )
        }
    }

    named<SignPluginTask>("signPlugin") {
        hexanaPublishPluginArchiveFile?.let {
            archiveFile.set(project.file(it))
        }
    }

    named<PublishPluginTask>("publishPlugin") {
        dependsOn(":analytics:api:verifyAnalyticsReleaseKey")
        hexanaPublishPluginArchiveFile?.let {
            val explicitPublishChannel = hexanaPublishChannel
                ?: throw GradleException(
                    "hexanaPublishChannel must be set when hexanaPublishPluginArchiveFile is set.",
                )
            val expectedBuild = when (explicitPublishChannel) {
                "default" -> "release"
                "nightly" -> "nightly"
                else -> throw GradleException(
                    "Unsupported hexanaPublishChannel '$explicitPublishChannel' when hexanaPublishPluginArchiveFile " +
                            "is set. Expected 'default' or 'nightly'.",
                )
            }
            val actualBuild = hexanaBuild.toString()
            if (actualBuild != expectedBuild) {
                throw GradleException(
                    "hexanaBuild must be '$expectedBuild' when publishing a prebuilt archive to " +
                            "'$explicitPublishChannel', but was '$actualBuild'.",
                )
            }
        }
    }

    patchPluginXml {
        changeNotes = provider {
            val item = when (hexanaBuild) {
                "release" -> changelog.get(version as String)
                else -> changelog.getUnreleased()
            }
            changelog.renderItem(
                item
                    .withHeader(false)
                    .withEmptySections(false),
                Changelog.OutputType.HTML
            )
        }
    }

    register<RunIdeTask>("buildEventsScheme") {
        group = "verification"
        description = "Generates Hexana FUS scheme artifact using the built-in IDE headless command"

        val rawOutputFile = layout.buildDirectory.file("fus/raw-scheme.txt")
        val outputFile = layout.buildDirectory.file("fus/scheme.txt")
        val errorsFile = layout.buildDirectory.file("fus/scheme.errors.txt")
        val pluginsFile = layout.buildDirectory.file("fus/plugins.txt")
        applySandboxFrom(project.tasks.named<PrepareSandboxTask>("prepareSandbox"))
        splitMode.set(false)
        pluginInstallationTarget.set(SplitModeAware.PluginInstallationTarget.BACKEND)
        outputs.file(outputFile)
        environment("FUS_DESCRIPTION_REGISTRATION_ENABLED", "true")
        environment("FUS_COLLECTOR_FILENAME_ENABLED", "true")
        // oldest version we can encounter
        environment("IDEA_BUILD_NUMBER", "243")
        args(
            "buildEventsScheme",
            "--pluginId=org.jetbrains.hexana",
            "--outputFile=${rawOutputFile.get().asFile.absolutePath}",
            "--errorsFile=${errorsFile.get().asFile.absolutePath}",
            "--pluginsFile=${pluginsFile.get().asFile.absolutePath}",
        )
        doLast {
            @Suppress("UNCHECKED_CAST")
            val rawScheme = JsonSlurper().parse(rawOutputFile.get().asFile) as MutableMap<String, Any?>

            @Suppress("UNCHECKED_CAST")
            val groups = rawScheme["scheme"] as List<Map<String, Any?>>
            rawScheme["scheme"] = groups.filter { group ->
                val pluginId = (group["plugin"] as? Map<*, *>)?.get("id") as? String
                val groupId = group["id"] as? String
                pluginId == "org.jetbrains.hexana" && groupId == "org.jetbrains.hexana"
            }
            outputFile.get().asFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(rawScheme)))
        }
    }
}

val generatedToolsetDir = layout.projectDirectory.dir("src/main/gen")
val verifiedToolsetDir = layout.buildDirectory.dir("generator-verify/toolset")
val feedbackFormContractFile = layout.buildDirectory.file("feedback/hexana-feedback-form-contract.json")

tasks.register<JavaExec>("generateHexanaToolset") {
    description = "Regenerates HexanaToolset.kt into src/main/gen; the output is checked into git."
    group = "generation"

    classpath = project(":mcp:tools-generator").extensions
        .getByType<SourceSetContainer>()
        .named("main").get().runtimeClasspath
    mainClass.set("org.jetbrains.hexana.mcp.tools.generator.IdeaToolsetMainKt")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(generatedToolsetDir.asFile.absolutePath)
    })

    inputs.files(project(":mcp:tools-generator").tasks.named("classes"))
    outputs.file(generatedToolsetDir.file("org/jetbrains/hexana/mcp/HexanaToolset.kt"))

    dependsOn(":mcp:tools-generator:classes")
}

tasks.register<JavaExec>("generateHexanaFeedbackFormContract") {
    description = "Generates the Hexana feedback form contract JSON for the feedback backend."
    group = "generation"

    mainClass.set("org.jetbrains.hexana.feedback.HexanaFeedbackContractKt")
    classpath = sourceSets.main.get().runtimeClasspath + configurations.compileClasspath.get()
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(feedbackFormContractFile.get().asFile.absolutePath)
    })
    outputs.file(feedbackFormContractFile)

    dependsOn(tasks.named("classes"))
}

val regenerateHexanaToolsetForVerification = tasks.register<JavaExec>("regenerateHexanaToolsetForVerification") {
    description = "Re-emits HexanaToolset.kt into build/ so verifyHexanaToolsetUpToDate can diff it."
    group = "verification"

    classpath = project(":mcp:tools-generator").extensions
        .getByType<SourceSetContainer>()
        .named("main").get().runtimeClasspath
    mainClass.set("org.jetbrains.hexana.mcp.tools.generator.IdeaToolsetMainKt")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(verifiedToolsetDir.get().asFile.absolutePath)
    })
    doFirst { verifiedToolsetDir.get().asFile.deleteRecursively() }

    dependsOn(":mcp:tools-generator:classes")
}

tasks.register("verifyHexanaToolsetUpToDate") {
    description = "Fails if src/main/gen/HexanaToolset.kt drifts from the tools-generator DSL."
    group = "verification"
    dependsOn(regenerateHexanaToolsetForVerification)
    mustRunAfter(tasks.named("generateHexanaToolset"))

    val committed = generatedToolsetDir.file("org/jetbrains/hexana/mcp/HexanaToolset.kt").asFile
    val fresh = verifiedToolsetDir.map { it.file("org/jetbrains/hexana/mcp/HexanaToolset.kt").asFile }

    inputs.file(committed)
    inputs.dir(verifiedToolsetDir)

    doLast {
        if (!committed.exists()) {
            error("Committed HexanaToolset.kt is missing at $committed. Run :idea-plugin:generateHexanaToolset.")
        }
        val freshFile = fresh.get()
        if (committed.readText().replace("\r\n", "\n") != freshFile.readText().replace("\r\n", "\n")) {
            error(
                "HexanaToolset.kt is out of date with the tools-generator DSL.\n" +
                    "  Committed:   ${committed.absolutePath}\n" +
                    "  Regenerated: ${freshFile.absolutePath}\n" +
                    "  Fix: ./gradlew :idea-plugin:generateHexanaToolset, then commit src/main/gen/."
            )
        }
    }
}

tasks.named("check") {
    dependsOn(tasks.named("verifyHexanaToolsetUpToDate"))
}

// The example scripts offered by the Add Script Tab dialog live once at the repo
// root and are bundled by both plugins, so the two dialogs cannot drift apart.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.layout.projectDirectory.dir("examples/scripting")) {
        into("hexana-scripts")
        include("*.js")
    }
}

// The scripting .d.ts references this plugin bundles from src/main/resources are
// generated by :mcp:scripting:generateHexanaScriptingDts. That task lives there,
// not here, so that packaging the VS Code extension — which bundles the same two
// files — does not have to build this module against the IntelliJ platform.

tasks.register("verifyReleaseWhatsNew") {
    description = "Fails release builds when the bundled What's New page for pluginVersion is missing or incomplete."
    group = "verification"

    val pluginVersion = baseVersion
    val releaseVersion = Regex("""^\s*(\d+)\.(\d+)""")
        .find(pluginVersion)
        ?.let { "${it.groupValues[1]}.${it.groupValues[2]}" }
        ?: throw GradleException("pluginVersion must start with <major>.<minor>, got '$pluginVersion'.")
    val whatsNewDirectory = layout.projectDirectory.dir("src/main/resources/whatsnew/$releaseVersion")
    val indexFile = whatsNewDirectory.file("index.html")
    val styleFile = whatsNewDirectory.file("style.css")
    val manifestFile = whatsNewDirectory.file("manifest.txt")
    val sourceFile = whatsNewDirectory.file("source.json")

    inputs.property("releaseVersion", releaseVersion)
    inputs.files(project.fileTree(whatsNewDirectory.asFile))
        .withPropertyName("whatsNewFiles")

    doLast {
        fun fail(message: String): Nothing = throw GradleException(
            "Invalid What's New resources for pluginVersion=$pluginVersion (resource version $releaseVersion): $message"
        )

        val root = whatsNewDirectory.asFile
        if (!root.isDirectory) {
            fail("missing directory ${root.relativeTo(projectDir)}")
        }

        val requiredFiles = listOf(indexFile, styleFile, manifestFile, sourceFile).map { it.asFile }
        val missingRequiredFiles = requiredFiles.filterNot { it.isFile }
        if (missingRequiredFiles.isNotEmpty()) {
            fail("missing required files: ${missingRequiredFiles.joinToString { it.relativeTo(projectDir).path }}")
        }

        val manifestEntries = manifestFile.asFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        val manifestEntrySet = manifestEntries.toSet()
        if (manifestEntries.size != manifestEntrySet.size) {
            fail("manifest.txt contains duplicate entries.")
        }
        val requiredManifestEntries = setOf("index.html", "style.css", "source.json")
        val missingManifestEntries = requiredManifestEntries - manifestEntrySet
        if (missingManifestEntries.isNotEmpty()) {
            fail("manifest.txt is missing required entries: ${missingManifestEntries.joinToString()}")
        }

        val missingManifestFiles = manifestEntrySet
            .map { it to root.resolve(it) }
            .filterNot { (_, file) -> file.isFile }
            .map { (entry, _) -> entry }
        if (missingManifestFiles.isNotEmpty()) {
            fail("manifest.txt references missing files: ${missingManifestFiles.joinToString()}")
        }

        fun localReferences(text: String): Set<String> {
            val htmlReferences = Regex("""\b(?:href|src)="([^"]+)"""")
                .findAll(text)
                .map { it.groupValues[1] }
            val cssReferences = Regex("""url\((['"]?)([^)'"]+)\1\)""")
                .findAll(text)
                .map { it.groupValues[2] }
            return (htmlReferences + cssReferences)
                .filterNot { reference ->
                    reference.startsWith("http://") ||
                        reference.startsWith("https://") ||
                        reference.startsWith("mailto:") ||
                        reference.startsWith("#") ||
                        reference.startsWith("data:")
                }
                .toSet()
        }

        val referencedAssets = localReferences(indexFile.asFile.readText()) + localReferences(styleFile.asFile.readText())
        val missingReferencedAssets = referencedAssets - manifestEntrySet
        if (missingReferencedAssets.isNotEmpty()) {
            fail("local HTML/CSS references are missing from manifest.txt: ${missingReferencedAssets.joinToString()}")
        }

        val sourceJson = JsonSlurper().parse(sourceFile.asFile) as Map<*, *>
        val sourceVersion = sourceJson["version"] as? String
        if (sourceVersion != releaseVersion) {
            fail("source.json version is '$sourceVersion', expected '$releaseVersion'.")
        }
        val clusters = sourceJson["clusters"] as? List<*>
        if (clusters.isNullOrEmpty()) {
            fail("source.json must contain at least one generated feature cluster.")
        }
    }
}

kotlin {
    jvmToolchain(25)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=21")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

// Exclude standard kotlin coroutines from runtime / testRuntime since IDEA is using its own implementation
configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-swing")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-jdk8")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-core-jvm")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-json")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-json-jvm")
}

sourceSets {
    main {
        java {
            srcDir("src/main/java")
            srcDir("src/main/gen")
        }
        kotlin {
            // Packaged for Driver @Remote UI tests; intentionally not registered as a plugin extension.
            srcDir("src/ui-tests-framework/kotlin")
        }
    }
}

// Hexana Suite run configuration: packaged as a v2 content module jar
// (lib/modules/org.jetbrains.hexana.suiteRunner.jar) so its dependencies on
// intellij.platform.smRunner / intellij.platform.testRunner stay OPTIONAL.
// 2025.2/2025.3 do not register those module names and skip the module (the
// suite feature is absent there); declaring them at plugin level instead
// disables the WHOLE plugin on those builds (TC build 1072434679). The module
// classloader adds the SM edges that 2026.2+ needs, where the SM classes live
// in the bundled intellij.testRunner.plugin rather than the core classpath.
val suiteRunner: SourceSet = sourceSets.create("suiteRunner") {
    kotlin {
        srcDir("src/suite-runner/kotlin")
    }
    resources.srcDir("src/suite-runner/resources")
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

// Friend-path to main so the module code keeps access to internal declarations
// (SuiteRunConfigurationModels helpers, CollectionPassCache, the script process handler).
kotlin.target.compilations.named("suiteRunner") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

val suiteRunnerJar = tasks.register<Jar>("suiteRunnerJar") {
    archiveFileName.set("org.jetbrains.hexana.suiteRunner.jar")
    from(suiteRunner.output)
}

tasks.withType<PrepareSandboxTask>().configureEach {
    from(suiteRunnerJar) {
        into(pluginName.map { "$it/lib/modules" })
    }
}

// Debugging of native programs through the platform's DAP client. A content module like suiteRunner, because
// intellij.platform.dap is not in every IDE.
val nativeDebug: SourceSet = sourceSets.create("nativeDebug") {
    kotlin {
        srcDir("src/native-debug/kotlin")
    }
    resources.srcDir("src/native-debug/resources")
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

kotlin.target.compilations.named("nativeDebug") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

val nativeDebugJar = tasks.register<Jar>("nativeDebugJar") {
    archiveFileName.set("org.jetbrains.hexana.nativeDebug.jar")
    from(nativeDebug.output)
}

tasks.withType<PrepareSandboxTask>().configureEach {
    from(nativeDebugJar) {
        into(pluginName.map { "$it/lib/modules" })
    }
}

// The idea-plugin unit tests exercise the suite run configuration and native debugging classes directly
// (including internal declarations, hence the friend-path association).
sourceSets.test {
    compileClasspath += suiteRunner.output + nativeDebug.output
    runtimeClasspath += suiteRunner.output + nativeDebug.output
}
kotlin.target.compilations.named("test") {
    associateWith(kotlin.target.compilations.getByName("suiteRunner"))
    associateWith(kotlin.target.compilations.getByName("nativeDebug"))
}

// --- Tests of native debugging -------------------------------------------------
// The normal test task runs them in the default IDE. The tasks below run the same class files in other IDEs, as users
// do. They download IDEs, so neither `check` nor a TeamCity list has them.

val nativeDebugTests = "org.jetbrains.hexana.debugger"
val nativeDebugOldIdeTest = "$nativeDebugTests.NativeDebugOldIdeTest"
val nativeDebugWithoutDapTest = "$nativeDebugTests.NativeDebugWithoutDapTest"

fun Test.runNativeDebugTests() {
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
}

tasks.test {
    // The tests with a real lldb-dap run only with -PrequireLldbDap. Then a missing lldb-dap or C compiler fails them.
    if (providers.gradleProperty("requireLldbDap").isPresent) systemProperty("hexana.requireLldbDap", "true")
    filter {
        excludeTestsMatching(nativeDebugOldIdeTest)
        excludeTestsMatching(nativeDebugWithoutDapTest)
    }
}

val testNativeDebugOn263 = intellijPlatformTesting.testIde.register("testNativeDebugOn263") {
    version = ideLibs.versions.nextIdeVersion
    useInstaller = false
    plugins {
        bundledModule("intellij.platform.dap")
    }
    task {
        description = "Runs the tests of native debugging, compiled for the default IDE, in IDEA 2026.3."
        runNativeDebugTests()
        systemProperty("hexana.requireLldbDap", "true")
        filter {
            includeTestsMatching("$nativeDebugTests.*")
            excludeTestsMatching(nativeDebugOldIdeTest)
            excludeTestsMatching(nativeDebugWithoutDapTest)
        }
    }
}

val testNativeDebugOnFloor = intellijPlatformTesting.testIde.register("testNativeDebugOnFloor") {
    type = IntelliJPlatformType.IntellijIdeaUltimate
    version = ideLibs.versions.floorIdeVersion
    useInstaller = false
    plugins {
        bundledPlugin("com.intellij.mcpServer")
    }
    task {
        description = "Checks in IDEA 2025.2 that Hexana loads and does not offer native debugging."
        runNativeDebugTests()
        filter { includeTestsMatching(nativeDebugOldIdeTest) }
    }
}

val nativeDebugJarWithoutDap = tasks.register<Jar>("nativeDebugJarWithoutDap") {
    description = "The native debugging module with a dependency that no IDE has."
    archiveFileName.set("org.jetbrains.hexana.nativeDebug.jar")
    destinationDirectory.set(layout.buildDirectory.dir("native-debug-without-dap"))
    from(nativeDebug.output) {
        filesMatching("org.jetbrains.hexana.nativeDebug.xml") {
            filter { it.replace("\"intellij.platform.dap\"", "\"intellij.platform.absent\"") }
        }
    }
}

val testNativeDebugWithoutDap = intellijPlatformTesting.testIde.register("testNativeDebugWithoutDap") {
    task {
        description = "Checks that Hexana loads in an IDE without the platform module intellij.platform.dap."
        runNativeDebugTests()
        filter { includeTestsMatching(nativeDebugWithoutDapTest) }
    }
    prepareSandboxTask {
        dependsOn(nativeDebugJarWithoutDap)
        val brokenJar = nativeDebugJarWithoutDap.flatMap { it.archiveFile }
        inputs.file(brokenJar)
        doLast {
            val modules = defaultDestinationDirectory.get().asFile.resolve("${pluginName.get()}/lib/modules")
            brokenJar.get().asFile.copyTo(modules.resolve(brokenJar.get().asFile.name), overwrite = true)
        }
    }
}

// The framework has to fit the IDE of the task. It is published by build number only.
dependencies {
    intellijPlatform {
        mapOf(
            testNativeDebugOn263.name to ideLibs.versions.nextIdeBuild,
            testNativeDebugOnFloor.name to ideLibs.versions.floorIdeBuild,
            testNativeDebugWithoutDap.name to ideLibs.versions.defaultIdeBuild,
        ).forEach { (task, build) ->
            testFramework(
                org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform,
                build.get(),
                configurationName = "intellijPlatformTestDependencies_$task",
            )
        }
    }
}

// --- Third-party notices -----------------------------------------------------
// THIRD-PARTY-NOTICES.md is generated from intellijPlatformRuntimeClasspath, the classpath that PrepareSandbox copies
// into the plugin's lib/ directory (it resolves a few versions differently from runtimeClasspath), so the ZIP and the
// notices cannot drift apart. verifyPluginThirdPartyNotices re-checks that on
// the built ZIP.

apply(from = rootProject.file("gradle/third-party-notices.gradle.kts"))

@Suppress("UNCHECKED_CAST")
val registerThirdPartyNotices = extra["registerThirdPartyNotices"] as (Map<String, Any?>) -> TaskProvider<Task>

val thirdPartyNoticesFile = layout.buildDirectory.file("generated/third-party-notices/THIRD-PARTY-NOTICES.md")
val thirdPartyNoticesListing = layout.buildDirectory.file("generated/third-party-notices/components.tsv")

val generateThirdPartyNotices = registerThirdPartyNotices(
    mapOf(
        "output" to thirdPartyNoticesFile,
        "listing" to thirdPartyNoticesListing,
        "title" to "Hexana IntelliJ Plugin: Third-Party Notices",
        "description" to "Generates THIRD-PARTY-NOTICES.md for the IntelliJ plugin ZIP.",
        "mavenClasspaths" to listOf(configurations.named("intellijPlatformRuntimeClasspath")),
        "requiredModules" to listOf("org.graalvm.polyglot:polyglot"),
    )
)

tasks.withType<PrepareSandboxTask>().configureEach {
    dependsOn(generateThirdPartyNotices)
    from(thirdPartyNoticesFile) {
        into(pluginName)
    }
}

val verifyPluginThirdPartyNotices = tasks.register("verifyPluginThirdPartyNotices") {
    group = "verification"
    description = "Verifies that the plugin ZIP contains THIRD-PARTY-NOTICES.md covering every bundled library."
    val pluginArchive = tasks.named<Zip>("buildPlugin").flatMap { it.archiveFile }
    dependsOn(tasks.named("buildPlugin"), generateThirdPartyNotices)
    inputs.file(pluginArchive)
    inputs.file(thirdPartyNoticesFile)
    inputs.file(thirdPartyNoticesListing)

    doLast {
        val listedFileNames = thirdPartyNoticesListing.get().asFile.readLines()
            .map { it.split('\t') }
            .filter { it.size == 3 && it[2].isNotEmpty() }
            .map { it[2] }
            .toSet()
        ZipFile(pluginArchive.get().asFile).use { zip ->
            val names = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList()
            val noticesEntryName = names.singleOrNull { it.count { c -> c == '/' } == 1 && it.endsWith("/THIRD-PARTY-NOTICES.md") }
                ?: throw GradleException("The plugin ZIP does not contain exactly one top-level THIRD-PARTY-NOTICES.md: $names")
            val packaged = zip.getInputStream(zip.getEntry(noticesEntryName)).use { it.readBytes() }
            if (!packaged.contentEquals(thirdPartyNoticesFile.get().asFile.readBytes())) {
                throw GradleException("$noticesEntryName in the plugin ZIP differs from the generated notices")
            }
            val ownJarPrefix = "${project.name}-"
            val unlisted = names
                .filter { it.contains("/lib/") && !it.contains("/lib/modules/") }
                .map { it.substringAfterLast('/') }
                .filterNot { it in listedFileNames }
                .filterNot { it.startsWith(ownJarPrefix) }
            if (unlisted.isNotEmpty()) {
                throw GradleException("Bundled libraries missing from THIRD-PARTY-NOTICES.md: $unlisted")
            }
        }
    }
}

val verifyNativeDebugPackaging = tasks.register("verifyNativeDebugPackaging") {
    group = "verification"
    description = "Verifies that the plugin ZIP has the native debugging module, and only in its own jar."
    val pluginArchive = tasks.named<Zip>("buildPlugin").flatMap { it.archiveFile }
    dependsOn(tasks.named("buildPlugin"))
    inputs.file(pluginArchive)

    doLast {
        val moduleJar = "/lib/modules/org.jetbrains.hexana.nativeDebug.jar"
        val local = "org/jetbrains/hexana/debugger/local/"
        val api = "org/jetbrains/hexana/debugger/api/"
        val problems = mutableListOf<String>()
        ZipFile(pluginArchive.get().asFile).use { zip ->
            val jars = zip.entries().asSequence().filter { it.name.endsWith(".jar") }.associate { entry ->
                entry.name to ZipInputStream(zip.getInputStream(entry)).use { jar ->
                    generateSequence { jar.nextEntry }.map { it.name }.toSet()
                }
            }
            val modules = jars.filterKeys { it.endsWith(moduleJar) }
            if (modules.size != 1) problems += "expected one entry *$moduleJar, found ${modules.keys}"
            for ((name, content) in modules) {
                logger.lifecycle("Native debugging module: $name")
                for (required in listOf("org.jetbrains.hexana.nativeDebug.xml", "${local}NativeDebugRunner.class")) {
                    if (required !in content) problems += "$name has no $required"
                }
                if (content.any { it.startsWith(api) && it.endsWith(".class") }) problems += "$name has classes of $api"
            }
            for ((name, content) in jars - modules.keys) {
                if (content.any { it.startsWith(local) && it.endsWith(".class") }) problems += "$name has classes of $local"
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Native debugging is not packaged correctly:\n" + problems.joinToString("\n") { "  $it" })
        }
    }
}

tasks.named("buildPlugin") {
    finalizedBy(verifyPluginThirdPartyNotices, verifyNativeDebugPackaging)
}

// --- verifyPlugin -PverifyCompatibilityOnly ------------------------------------
// The whole plugin has uses of internal API, so INTERNAL_API_USAGES can't be a failure level. The new package must not
// have any, and that is read from the Verifier's own reports.
if (verifyCompatibilityOnly) {
    tasks.named<VerifyPluginTask>("verifyPlugin") {
        val reports = layout.buildDirectory.dir("reports/pluginVerifier")
        val expectedIdes = listOf("IU-262.", "IU-263.")
        doFirst { reports.get().asFile.deleteRecursively() }
        doLast {
            val problems = mutableListOf<String>()
            for (prefix in expectedIdes) {
                val verdicts = reports.get().asFile.listFiles().orEmpty()
                    .filter { it.name.startsWith(prefix) }
                    .flatMap { ide -> ide.resolve("plugins/org.jetbrains.hexana").listFiles().orEmpty().toList() }
                    .map { it.resolve("verification-verdict.txt") }
                    .filter { it.isFile }
                if (verdicts.isEmpty()) problems += "no report for $prefix*"
                for (file in verdicts) {
                    val ide = file.parentFile.parentFile.parentFile.parentFile.name
                    val verdict = file.readText().trim()
                    val internal = file.resolveSibling("internal-api-usages.txt").takeIf { it.isFile }?.readLines().orEmpty()
                        .filter { "org.jetbrains.hexana.debugger" in it }
                    logger.lifecycle("$ide: $verdict; internal API in org.jetbrains.hexana.debugger: ${internal.size}")
                    if (!verdict.startsWith("Compatible")) problems += "$ide: $verdict"
                    internal.mapTo(problems) { "$ide: $it" }
                }
            }
            if (problems.isNotEmpty()) {
                throw GradleException("Not compatible:\n" + problems.joinToString("\n") { "  $it" })
            }
        }
    }
}
