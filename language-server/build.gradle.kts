plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

group = "org.jetbrains.hexana"
version = providers.gradleProperty("hexanaToolsVersion").get()

dependencies {
    implementation(project(":binaryProvider"))
    implementation(project(":plugins-shared"))
    implementation(project(":encdec"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

application {
    applicationName = "hexana-language-server"
    mainClass = "org.jetbrains.hexana.lsp.MainKt"
    applicationDefaultJvmArgs = listOf("-Dhexana.version=$version")
}

// FFM (`Arena`, `FileChannel.map(mode, offset, size, arena)`) is final in Java 22.
kotlin {
    jvmToolchain(25)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=22")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(22)
}

tasks.named<Test>("test") {
    // The 3 GiB fixtures are sparse files; the mapping is not heap.
    maxHeapSize = "1g"
}
