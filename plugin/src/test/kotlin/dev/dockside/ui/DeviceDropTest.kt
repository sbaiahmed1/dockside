package dev.dockside.ui

import com.intellij.ide.dnd.DnDNativeTarget
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.awt.datatransfer.StringSelection
import java.io.File

class DeviceDropTest : BasePlatformTestCase() {
    fun testTakesTheFilesOfADropFromOutside() {
        fun dropped(data: java.awt.datatransfer.Transferable) = DeviceDrop.files(DnDNativeTarget.EventInfo(data.transferDataFlavors, data))
        val files = listOf(File("/tmp/a.png"), File("/tmp/b.pdf"))
        assertEquals(files, dropped(object : java.awt.datatransfer.Transferable {
            override fun getTransferDataFlavors() = arrayOf(java.awt.datatransfer.DataFlavor.javaFileListFlavor)
            override fun isDataFlavorSupported(flavor: java.awt.datatransfer.DataFlavor) = flavor == java.awt.datatransfer.DataFlavor.javaFileListFlavor
            override fun getTransferData(flavor: java.awt.datatransfer.DataFlavor) = files
        }))
        assertEquals(emptyList<File>(), dropped(StringSelection("text")))
    }

    fun testSaysWhyFilesCouldNotBeSent() {
        val said = mutableListOf<String>()
        DeviceDrop.send(project, CoroutineScope(Dispatchers.Unconfined), listOf(File("/tmp/a.png"))) { said += it }
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("no answer", { said.size == 2 }, 10)
        assertEquals(listOf("Adding a.png to the device…", "No running device is selected."), said)
    }
}
