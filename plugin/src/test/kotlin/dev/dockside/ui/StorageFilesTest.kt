package dev.dockside.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.UIUtil
import dev.dockside.device.DeviceManager
import dev.dockside.host.getInstance
import dev.dockside.ide.DocksideSettings
import kotlinx.coroutines.runBlocking
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFrame

/**
 * The Storage tab's Files on DOCKSIDE_TEST_DEVICE, which has examples/expo-app installed:
 * `DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_DEVICE=<udid or AVD name>`.
 */
class StorageFilesTest : BasePlatformTestCase() {
    fun testOpensAFolderAndAFile() {
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1" || wanted == null) return
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        devices.select(devices.devices.value.first { it.id == wanted })
        waitFor({ wanted }) { devices.selected.value?.id == wanted }
        // Not run from here: its identifier is the project's.
        DocksideSettings.getInstance(project).state.appRoot = File("../examples/expo-app").canonicalPath

        // Where the copies are opened from.
        VfsRootAccess.allowRootAccess(testRootDisposable, System.getProperty("java.io.tmpdir"), File(System.getProperty("java.io.tmpdir")).canonicalPath)
        val panel = StoragePanel(project, testRootDisposable)
        val frame = JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(1000, 400); addNotify(); validate() }
        val table = UIUtil.findComponentsOfType(panel, JBTable::class.java).first { it.isVisible }
        fun names() = (0 until table.rowCount).map { table.getValueAt(it, 0) as String }
        fun open(name: String) {
            waitFor({ "$name in ${names()}" }) { name in names() }
            val row = names().indexOf(name)
            table.selectionModel.setSelectionInterval(row, row)
            val at = table.getCellRect(row, 0, true)
            table.dispatchEvent(MouseEvent(table, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, at.x + 2, at.y + 2, 2, false, MouseEvent.BUTTON1))
        }
        // Without the app, the files are still there.
        panel.refresh()
        val (folder, file) = if (devices.selected.value!!.platform == dev.dockside.device.DevicePlatform.IOS) "tmp" to "ReactNativeDevBundle.js" else "shared_prefs" to "${APP}_preferences.xml"
        open("$folder/")
        waitFor({ file }) { file in names() }
        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
        frame.validate()
        image.createGraphics().also { panel.paint(it); it.dispose() }
        ImageIO.write(image, "png", File("build/device-test").apply { mkdirs() }.resolve("storage-files.png"))
        open(file)
        val editors = FileEditorManager.getInstance(project)
        waitFor({ "the editor: ${UIUtil.findComponentsOfType(panel, JBLabel::class.java).map { it.text }}" }) { editors.openFiles.any { it.name == file } }
        val opened = editors.openFiles.first { it.name == file }
        assertFalse("a copy is not edited", opened.isWritable)
        assertTrue(VfsUtilCore.virtualToIoFile(opened).length() > 0)
        editors.closeFile(opened)
        open("..")
        waitFor({ "the top folder" }) { "$folder/" in names() && ".." !in names() }
        frame.dispose()
    }

    private fun waitFor(what: () -> String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!done()) {
            assertTrue("no ${what()}", System.currentTimeMillis() < end)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    private companion object {
        const val APP = "dev.dockside.examples.expoapp"
    }
}
