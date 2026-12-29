package org.jetbrains.hexana.debugger

import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.application.PathManager
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.api.NativeDebugProvider
import org.jetbrains.hexana.debugger.local.NativeDebugSupport
import org.jetbrains.hexana.wat.psi.WatLexer
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * Hexana also has to load where the platform has no DAP client. So only the content module may use the client, and only
 * the few types that are the same in 2026.2 and 2026.3.
 */
class NativeDebugDescriptorTest : NativeDebugTestCase() {
    private val dapTypes = Regex("""(?:com/intellij/platform/dap|org/eclipse/lsp4j|com/jetbrains/dap)/[\w/$]+""")

    private val allowed = listOf(
        "DebugAdapterSupportProvider",
        "DebugAdapterDescriptor",
        "DebugAdapterId",
        "DapProcessStarter",
        "DapStartRequest",
        "DapBreakpointsDescription",
        "connection/CommandLineDebugAdapterHandle",
        "connection/DebugAdapterHandle",
    ).map { "com/intellij/platform/dap/$it" }

    private val pluginXml: String by lazy {
        javaClass.classLoader.getResources("META-INF/plugin.xml").asSequence().map { it.readText() }
            .first { "<id>org.jetbrains.hexana</id>" in it }
    }

    /** DAP types by class file, for all class files that are packaged with [sample]. */
    private fun dapTypesByClass(sample: Class<*>): Map<String, Set<String>> {
        val root = Path.of(PathManager.getJarPathForClass(sample) ?: error("no location of $sample"))
        val classes = if (Files.isDirectory(root)) {
            Files.walk(root).use { files ->
                files.filter { it.toString().endsWith(".class") }.toList()
                    .associate { root.relativize(it).toString() to Files.readAllBytes(it) }
            }
        } else {
            ZipFile(root.toFile()).use { zip ->
                zip.entries().asSequence().filter { it.name.endsWith(".class") }
                    .associate { it.name to zip.getInputStream(it).use { stream -> stream.readBytes() } }
            }
        }
        assertTrue("${sample.name} is not in $root", sample.name.replace('.', '/') + ".class" in classes)
        return classes.mapValues { (_, bytes) -> dapTypes.findAll(String(bytes, Charsets.ISO_8859_1)).map { it.value }.toSet() }
            .filterValues { it.isNotEmpty() }
    }

    @Test
    fun extensionPointIsInTheMainDescriptor() {
        val point = Regex("""<extensionPoint\s[^>]*name="nativeDebugProvider"[^>]*>""").find(pluginXml)?.value
        assertNotNull("no extension point nativeDebugProvider in plugin.xml", point)
        assertTrue(point!!, "interface=\"org.jetbrains.hexana.debugger.api.NativeDebugProvider\"" in point)
        assertTrue(point, "dynamic=\"true\"" in point)
        // The build can add attributes to the packaged file. "required" would stop Hexana from loading without the client.
        val module = Regex("""<module\s[^>]*name="org\.jetbrains\.hexana\.nativeDebug"[^>]*>""").find(pluginXml)?.value
        assertNotNull("no content module org.jetbrains.hexana.nativeDebug in plugin.xml", module)
        assertFalse(module!!, "required" in module)
    }

    @Test
    fun mainDescriptorDoesNotNeedTheDapModule() {
        assertFalse("intellij.platform.dap" in pluginXml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), ""))
        val module = javaClass.classLoader.getResource("org.jetbrains.hexana.nativeDebug.xml")?.readText()
            ?: error("no descriptor org.jetbrains.hexana.nativeDebug.xml")
        assertTrue("<module name=\"intellij.platform.dap\"/>" in module)
    }

    @Test
    fun mainClassesDoNotUseTheDapModule() {
        // The Kotlin and the Java classes can be in different folders.
        val javaSample = WatLexer::class.java
        for (sample in listOf(HexanaBundle::class.java, NativeDebugProvider::class.java, javaSample)) {
            assertEquals(emptyMap<String, Set<String>>(), dapTypesByClass(sample))
        }
    }

    @Test
    fun moduleUsesOnlyTheStableDapTypes() {
        val byClass = dapTypesByClass(NativeDebugSupport::class.java)
        val used = byClass.values.flatten().toSet()
        assertTrue("the module does not start a DAP session: $used", "com/intellij/platform/dap/DapProcessStarter" in used)
        val other = byClass.mapValues { (_, types) -> types.filter { it.substringBefore('$') !in allowed } }
            .filterValues { it.isNotEmpty() }
        assertEquals(emptyMap<String, List<String>>(), other)
    }

    @Test
    fun moduleIsLoaded() {
        assertTrue(ProgramRunner.PROGRAM_RUNNER_EP.extensionList.any { it.runnerId == NATIVE_RUNNER_ID })
        assertNotNull(breakpointType(LINE_TYPE_ID))
        assertNotNull(breakpointType(CRASH_TYPE_ID))
    }
}
