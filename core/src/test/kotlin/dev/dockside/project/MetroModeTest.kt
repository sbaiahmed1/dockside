package dev.dockside.project

import dev.dockside.core.settings.BuildMode
import dev.dockside.core.testContext
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Custom build commands replace the native build only: the bundler stays the project's own. */
class MetroModeTest {
    private val ctx = testContext("MetroModeTest", root = null)

    @After
    fun tearDown() = ctx.close()

    private fun app(kind: ProjectKind) = RnProject(File("app"), kind, "0.88.1", if (kind == ProjectKind.EXPO) "58.0.0" else null, true, true)

    @Test
    fun `custom builds keep the project's bundler`() {
        val metro = MetroService.getInstance(ctx)
        ctx.settings.state.buildMode = BuildMode.CUSTOM
        assertEquals(BuildMode.CUSTOM, metro.effectiveMode(app(ProjectKind.EXPO)))
        assertEquals(BuildMode.EXPO, metro.bundlerMode(app(ProjectKind.EXPO)))
        assertEquals(BuildMode.REACT_NATIVE_CLI, metro.bundlerMode(app(ProjectKind.REACT_NATIVE_CLI)))

        ctx.settings.state.buildMode = BuildMode.AUTO
        assertEquals(BuildMode.EXPO, metro.bundlerMode(app(ProjectKind.EXPO)))
        ctx.settings.state.buildMode = BuildMode.REACT_NATIVE_CLI
        assertEquals(BuildMode.REACT_NATIVE_CLI, metro.bundlerMode(app(ProjectKind.EXPO)))
    }
}
