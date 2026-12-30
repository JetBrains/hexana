package org.jetbrains.hexana.run

import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.shared.CdpSourceLocationResolver
import java.io.File

/** Node.js and browser sessions with the modules of `debugInfo/dwarf-fixtures`, whose sources are in the project. */
abstract class CdpSessionTestCase : BasePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        VfsRootAccess.allowRootAccess(testRootDisposable, WasmDebugFixtures.file("c-dwarf5-O0").parentFile.canonicalPath)
        for (source in listOf("wasm_debug.c", "wasm_second.c")) {
            val file = File(WasmDebugFixtures.file(source).parentFile, "../../src/$source").canonicalFile
            myFixture.addFileToProject(source, file.readText())
        }
    }

    /** A session that was attached without a local file: Hexana reads the module from the target. */
    internal fun <T> attached(module: String, check: (FakeCdpSession) -> T): T =
        FakeCdpSession(project, WasmDebugFixtures.bytes(module)).use { check(it.start()) }

    /** A session that the IDE started, with the debug info that was read before the start. */
    internal fun <T> launched(module: String, check: (FakeCdpSession) -> T): T {
        val bytes = WasmDebugFixtures.bytes(module)
        val variables = WasmDwarfVariableResolver.load(bytes)
        val positions = CdpSourceLocationResolver.load(bytes)
        val session = FakeCdpSession(project, bytes) { session, console, handler, url ->
            CdpDebugProcess(
                session, console, handler, url, WasmEngine.NODE_JS,
                dwarfVariableResolver = variables.resolver,
                sourceLocationResolver = positions.resolver,
                wasmFilePath = WasmDebugFixtures.file(module).canonicalPath,
                missing = variables.missing + positions.missing,
            )
        }
        return session.use { check(it.start()) }
    }
}
