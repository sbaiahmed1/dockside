package dev.dockside.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.network.NetworkService
import java.io.File

/** Renders the Network panel with a GraphQL request selected into network-graphql.png, for a look. Opt in with `DOCKSIDE_RENDER_DIR=<folder>`. */
class NetworkGraphQlRenderTest : BasePlatformTestCase() {
    fun testRendersAGraphQlRequest() {
        val dir = System.getenv("DOCKSIDE_RENDER_DIR") ?: return
        val panel = NetworkPanel(project, testRootDisposable)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        sendGraphQl(NetworkService.getInstance(project.dockside))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val frame = javax.swing.JFrame()
        try {
            frame.rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(frame.rootPane)
            frame.contentPane.add(panel)
            frame.setSize(900, 560)
            frame.addNotify()
            frame.validate()
            repeat(3) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(100) }
            assertEquals(listOf("200 GetUser (failed)"), panel.rowsForTest("GetUser"))
            panel.showForTest("graphql", 0)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val image = java.awt.image.BufferedImage(900, 560, java.awt.image.BufferedImage.TYPE_INT_RGB)
            frame.contentPane.paint(image.graphics)
            javax.imageio.ImageIO.write(image, "png", File(dir, "network-graphql.png"))
        } finally {
            frame.dispose()
        }
    }
}
