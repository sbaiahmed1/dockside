package dev.dockside.ide

import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import dev.dockside.core.settings.BuildMode
import dev.dockside.core.settings.ProjectSettings
import dev.dockside.host.dockside

class DocksideSettingsTest : BasePlatformTestCase() {
    /** What workspace.xml held before the settings moved to core (version 1: the port was the automatic one). */
    private val saved = """
        <component name="DocksideSettings">
          <option name="appRoot" value="apps/mobile" />
          <option name="buildMode" value="CUSTOM" />
          <option name="metroPort" value="8082" />
          <option name="customIosBuild" value="make ios" />
          <option name="flavor" value="staging" />
          <option name="autoAttachDebugger" value="false" />
          <option name="metroEnv">
            <map>
              <entry key="API_URL" value="https://staging.example" />
            </map>
          </option>
        </component>
    """.trimIndent()

    fun testSettingsSavedBeforeTheCoreStillLoad() {
        val loaded = XmlSerializer.deserialize(JDOMUtil.load(saved), ProjectSettings::class.java)
        val settings = DocksideSettings().apply { loadState(loaded) }.state
        assertEquals("apps/mobile", settings.appRoot)
        assertEquals(BuildMode.CUSTOM, settings.buildMode)
        assertEquals("make ios", settings.customIosBuild)
        assertEquals("staging", settings.flavor)
        assertFalse(settings.autoAttachDebugger)
        assertEquals(mapOf("API_URL" to "https://staging.example"), settings.metroEnv)
        // Migrated: the old port is kept as the automatic preference only.
        assertEquals(0, settings.metroPort)
        assertEquals(8082, settings.autoMetroPort)
        assertEquals(2, settings.settingsVersion)
    }

    fun testTheCoreReadsTheIdesSettings() {
        DocksideSettings.getInstance(project).state.flavor = "preview"
        try {
            assertEquals("preview", project.dockside.settings.state.flavor)
        } finally {
            DocksideSettings.getInstance(project).state.flavor = ""
        }
    }
}
