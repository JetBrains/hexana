package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointType
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Opens a project with the breakpoints that an older version of the plugin left on disk. [OLD_WORKSPACE] and [OLD_REGISTRY] are
 * what it wrote: one of two breakpoints was disabled in the Breakpoints dialog, then the IDE was restarted once. On that restart
 * the old version lost the ids of both XBreakpoints and created them again, always enabled.
 */
class BreakpointUpgradeTest : BasePlatformTestCase() {
    private lateinit var settings: Path
    private val workspace get() = settings.resolve("workspace.xml")
    private val registryFile get() = settings.resolve("hexanaBinaryBreakpoints.xml")

    override fun setUp() {
        super.setUp()
        settings = FileUtil.createTempDirectory("breakpoint-upgrade", null).toPath().resolve(".idea").createDirectory()
        workspace.writeText(OLD_WORKSPACE)
        registryFile.writeText(OLD_REGISTRY)
    }

    fun testDisabledBreakpoint_staysDisabled() {
        val expected = mapOf(DISABLED to false, ENABLED to true)
        inProject { project ->
            assertEquals("the registry after the upgrade", expected, registry(project))
            assertEquals("the XBreakpoints after the upgrade", expected, xbps(project))
        }
        inProject { project ->
            assertEquals("the registry after one more restart", expected, registry(project))
            assertEquals("the XBreakpoints after one more restart", expected, xbps(project))
        }
    }

    fun testChangeInTheDialog_survivesARestart() {
        val expected = mapOf(DISABLED to true, ENABLED to false)
        inProject { project ->
            for (xbp in findXbps(project)) xbp.isEnabled = expected.getValue(xbp.properties.registryId)
            assertEquals(expected, registry(project))
        }
        inProject { project ->
            assertEquals(expected, registry(project))
            assertEquals(expected, xbps(project))
        }
    }

    /** For example by an update from version control. `workspace.xml` still has the state of the last session. */
    fun testRegistryFileChangedWhileClosed_wins() {
        inProject { project -> assertEquals(mapOf(DISABLED to false, ENABLED to true), xbps(project)) }

        // Each breakpoint gets the state of the other one.
        registryFile.writeText(OLD_REGISTRY.replace(DISABLED, "swap").replace(ENABLED, DISABLED).replace("swap", ENABLED))
        inProject { project ->
            assertEquals(mapOf(DISABLED to true, ENABLED to false), registry(project))
            assertEquals(mapOf(DISABLED to true, ENABLED to false), xbps(project))
        }

        // One breakpoint is gone, and another one is new.
        registryFile.writeText(OLD_REGISTRY.replace(ENABLED, ADDED))
        inProject { project ->
            assertEquals(mapOf(DISABLED to false, ADDED to true), registry(project))
            assertEquals(mapOf(DISABLED to false, ADDED to true), xbps(project))
        }
    }

    /** Nothing but [HexanaBinaryBreakpointProperties.enabledInSync] changes in the first run. */
    fun testMarkerAlone_isSaved() {
        workspace.writeText(OLD_WORKSPACE.replace(ROWS_WITHOUT_ID, ""))
        registryFile.writeText(OLD_REGISTRY.replace(REGISTRY_DISABLED, ""))
        val bothEnabled = mapOf(DISABLED to true, ENABLED to true)
        inProject { project -> assertEquals(bothEnabled, xbps(project)) }

        // Without the marker, a disabled XBreakpoint would win.
        workspace.writeText(workspace.readText().replace(XBP_ENABLED, ""))
        inProject { project ->
            assertEquals(bothEnabled, registry(project))
            assertEquals(bothEnabled, xbps(project))
        }
    }

    /** The old version never disabled an XBreakpoint itself, so this is the user's choice too. */
    fun testDisabledInTheDialogOnly_staysDisabled() {
        workspace.writeText(OLD_WORKSPACE.replace(XBP_ENABLED, ""))
        inProject { project ->
            assertEquals(mapOf(DISABLED to false, ENABLED to false), registry(project))
            assertEquals(mapOf(DISABLED to false, ENABLED to false), xbps(project))
        }
    }

    /** One run of the IDE. The settings are saved at its end. */
    private fun inProject(check: (Project) -> Unit) {
        val project = PlatformTestUtil.loadAndOpenProject(settings.parent, testRootDisposable)
        try {
            project.service<XBreakpointMirror>()
            PlatformTestUtil.waitWithEventsDispatching(
                "both stores have the same breakpoints",
                { findXbps(project).map { it.properties?.registryId }.toSet() == registry(project).keys },
                10,
            )
            check(project)
            PlatformTestUtil.saveProject(project, true)
        } finally {
            PlatformTestUtil.forceCloseProjectWithoutSaving(project)
        }
        assertTrue("the breakpoints are saved", DISABLED in workspace.readText())
    }

    private fun registry(project: Project) =
        BinaryBreakpointRegistry.getInstance(project).breakpoints.value.associate { it.id to it.enabled }

    private fun xbps(project: Project) = findXbps(project).associate { it.properties.registryId to it.isEnabled }

    private fun findXbps(project: Project): Collection<XBreakpoint<HexanaBinaryBreakpointProperties>> =
        XDebuggerManager.getInstance(project).breakpointManager
            .getBreakpoints(XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(HexanaBinaryBreakpointType::class.java))

    private companion object {
        const val DISABLED = "cd6fdbd2-5ff4-4bf8-be91-3f01f9d0081a"
        const val ENABLED = "248386bc-e5d3-49b6-a0fc-f97c484e746b"
        const val ADDED = "7dfae90d-c360-4e0d-ae44-5dd24ff82117"
        const val XBP_ENABLED = "enabled=\"true\" "
        const val REGISTRY_DISABLED = "<option name=\"enabled\" value=\"false\" />"
        val ROWS_WITHOUT_ID = Regex("<breakpoint [^>]*>\\s*<option name=\"timeStamp\" value=\"[12]\" />\\s*</breakpoint>")

        val OLD_WORKSPACE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project version="4">
              <component name="XDebuggerManager">
                <breakpoint-manager>
                  <breakpoints>
                    <breakpoint type="HexanaBinaryBreakpoint">
                      <option name="timeStamp" value="1" />
                    </breakpoint>
                    <breakpoint enabled="true" type="HexanaBinaryBreakpoint">
                      <option name="timeStamp" value="2" />
                    </breakpoint>
                    <breakpoint enabled="true" type="HexanaBinaryBreakpoint">
                      <properties registryId="$DISABLED" />
                      <option name="timeStamp" value="3" />
                    </breakpoint>
                    <breakpoint enabled="true" type="HexanaBinaryBreakpoint">
                      <properties registryId="$ENABLED" />
                      <option name="timeStamp" value="4" />
                    </breakpoint>
                  </breakpoints>
                </breakpoint-manager>
              </component>
            </project>
        """.trimIndent()

        val OLD_REGISTRY = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project version="4">
              <component name="HexanaBinaryBreakpoints">
                <option name="entries">
                  <BinaryBreakpointEntry>
                    <option name="byteOffset" value="1" />
                    <option name="enabled" value="false" />
                    <option name="funcIdx" value="0" />
                    <option name="funcName" value="f" />
                    <option name="id" value="$DISABLED" />
                    <option name="instrOrdinal" value="1" />
                    <option name="kind" value="wasm" />
                    <option name="sha256" value="sha" />
                  </BinaryBreakpointEntry>
                  <BinaryBreakpointEntry>
                    <option name="byteOffset" value="2" />
                    <option name="funcIdx" value="0" />
                    <option name="funcName" value="f" />
                    <option name="id" value="$ENABLED" />
                    <option name="instrOrdinal" value="2" />
                    <option name="kind" value="wasm" />
                    <option name="sha256" value="sha" />
                  </BinaryBreakpointEntry>
                </option>
              </component>
            </project>
        """.trimIndent()
    }
}
