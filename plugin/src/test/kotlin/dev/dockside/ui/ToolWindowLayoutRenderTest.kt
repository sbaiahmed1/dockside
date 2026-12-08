package dev.dockside.ui

import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.host.getInstance
import java.awt.Component
import java.awt.Container
import java.io.File

/**
 * Renders the Dockside window's layout (device side with its two toolbar rows, the grouped tools) into
 * PNGs for a look: build/device-test/layout-*.png. No device needed. Opt in with `DOCKSIDE_DEVICE_TESTS=1`.
 */
class ToolWindowLayoutRenderTest : BasePlatformTestCase() {
    fun testRendersTheLayout() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        val d = testRootDisposable
        val tabs = ToolTabs(project)
        tabs.addGroup("Inspect", "Styles" to StylePanel(project, d), "Components" to ComponentsPanel(project, d), "Accessibility" to AccessibilityPanel(project, d),
            "Previews" to PreviewsPanel(project, d), "Design" to DesignPanel(project, d), "Animations" to AnimationsPanel(project, d))
        tabs.addGroup("Data", "Logs" to LogsPanel(project, d), "Network" to NetworkPanel(project, d), "State" to StatePanel(project, d),
            "Storage" to StoragePanel(project, d), "Crashes" to CrashesPanel(project, d), "Performance" to PerformancePanel(project, d))
        tabs.addGroup("Output", "Metro" to javax.swing.JPanel(), "Build" to javax.swing.JPanel(), "Native Logs" to javax.swing.JPanel())
        tabs.addGroup("Ship", "Release" to ReleasePanel(project, d), "Bundle" to BundlePanel(project, d), "EAS" to EasPanel(project, d),
            "New Arch" to ArchitecturePanel(project, d), "Localization" to LocalizationPanel(project, d), "Push & Links" to PushPanel(project, d))
        tabs.restore()
        val split = com.intellij.ui.OnePixelSplitter(false, 0.42f).apply {
            setHonorComponentsMinimumSize(false)
            firstComponent = DevicePanel(project, d)
            secondComponent = tabs
        }
        val frame = javax.swing.JFrame().apply {
            rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane)
            contentPane.add(split)
            setSize(1100, 760)
            addNotify()
        }
        // The iPad simulator (or DOCKSIDE_TEST_DEVICE), streaming.
        val manager = dev.dockside.device.DeviceManager.getInstance(project)
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        kotlinx.coroutines.runBlocking { manager.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE") ?: "272B99C7-5A16-4C29-8879-DFAF3C7F517E"
        manager.devices.value.firstOrNull { it.id == wanted }?.let { device ->
            manager.select(device)
            val deadline = System.currentTimeMillis() + 120_000
            while (manager.session.value?.frames?.value == null && System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(200)
            }
        }
        val out = File("build/device-test").apply { mkdirs() }
        fun render(name: String, width: Int = 1100) {
            frame.setSize(width, 760)
            frame.validate()
            repeat(3) {
                toolbars(frame.contentPane).forEach { it.updateActionsImmediately() }
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(300)
                frame.validate()
            }
            val image = java.awt.image.BufferedImage(split.width, split.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
            image.createGraphics().also { split.paint(it); it.dispose() }
            javax.imageio.ImageIO.write(image, "png", File(out, "layout-$name.png"))
        }
        tabs.select("Network"); render("data")
        tabs.select("Styles"); render("inspect")
        tabs.select("Release"); render("narrow", 760)
        assertEquals("Release", tabs.selectedTool?.title)
        assertEquals("Ship", tabs.selectedGroup?.name)
        frame.dispose()
    }

    private fun toolbars(c: Component): List<ActionToolbarImpl> =
        (if (c is ActionToolbarImpl) listOf(c) else emptyList()) + ((c as? Container)?.components?.flatMap { toolbars(it) } ?: emptyList())
}
