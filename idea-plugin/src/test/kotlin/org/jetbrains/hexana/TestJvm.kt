package org.jetbrains.hexana

import java.io.File

/** Starts a JVM with the class path of the running test and [mainClass]. Its error output goes to the test's. */
internal fun startTestJvm(mainClass: String, args: List<String> = emptyList(), jvmArgs: List<String> = emptyList()): Process {
    val java = File(System.getProperty("java.home"), "bin/java").path
    // The class path is too long for a Windows command line.
    val argFile = File.createTempFile("hexana-test-jvm", ".args").apply { deleteOnExit() }
    argFile.writeText("-cp\n\"" + System.getProperty("java.class.path").replace("\\", "\\\\") + "\"\n")
    return ProcessBuilder(listOf(java, "@" + argFile.path) + jvmArgs + mainClass + args)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start()
}
