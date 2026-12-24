package dev.dockside.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.device.EditKey
import dev.dockside.settings.DeviceSettingsService.Edited
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import javax.swing.JPanel

/** The clipboard here is the test IDE's own, not the Mac's. */
class DeviceEditActionsTest : BasePlatformTestCase() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val asked = ArrayList<Pair<EditKey, String>>()
    private val said = ArrayList<String>()
    private var answer = Edited()

    override fun tearDown() {
        scope.cancel()
        super.tearDown()
    }

    private fun clipboard(): String? = CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor)

    fun testTheIdesShortcutsActOnTheDevice() {
        val screen = JPanel()
        DeviceEditAction.install(screen, testRootDisposable, scope, { key, text -> asked += key to text; answer }, { said += it })
        fun press(ideAction: String) {
            val shortcuts = ActionManager.getInstance().getAction(ideAction).shortcutSet
            val action = ActionUtil.getActions(screen).single { it.shortcutSet == shortcuts }
            val before = asked.size
            action.actionPerformed(TestActionEvent.createTestEvent())
            PlatformTestUtil.waitWithEventsDispatching("the device was not asked", { asked.size > before }, 5)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }

        CopyPasteManager.getInstance().setContents(StringSelection("from the Mac"))
        press(IdeActions.ACTION_PASTE)
        press(IdeActions.ACTION_SELECT_ALL)
        answer = Edited(problem = "No text is selected.")
        press(IdeActions.ACTION_CUT)
        assertEquals("left alone", "from the Mac", clipboard())
        answer = Edited(text = "from the app")
        press(IdeActions.ACTION_COPY)
        assertEquals("from the app", clipboard())
        assertEquals(listOf(EditKey.PASTE to "from the Mac", EditKey.SELECT_ALL to "", EditKey.CUT to "", EditKey.COPY to ""), asked)
        assertEquals(listOf("No text is selected.", "Copied from the device (12 characters)"), said)
    }
}
