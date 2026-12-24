package dev.dockside.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_SHORT
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.text
import com.intellij.ui.dsl.builder.whenItemSelectedFromUi
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBUI
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.host.getInstance
import dev.dockside.settings.AppPermission
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import dev.dockside.settings.PermissionAction
import dev.dockside.settings.TextSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

/** A popover with the selected device's settings; every control applies immediately. */
object DeviceSettingsPopup {
    fun show(project: Project, scope: CoroutineScope, anchor: RelativePoint) {
        val settings = DeviceSettingsService.getInstance(project)
        val device = DeviceManager.getInstance(project).selected.value
        val ios = device?.platform == DevicePlatform.IOS
        // Apple's tools (simctl) change settings on simulators only: on an iPhone, only links work.
        val physicalIos = ios && device != null && dev.dockside.device.ios.Devicectl.isPhysical(device)
        // Fingerprints are the emulator's (adb emu finger), not a phone's.
        val androidPhone = !ios && device?.id?.startsWith(dev.dockside.device.android.AndroidDeviceProvider.PHONE) == true

        fun apply(what: String, action: suspend () -> Unit) {
            scope.launch {
                runCatching { action() }.onFailure {
                    NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                        .createNotification("Could not change $what", it.message ?: it.toString(), NotificationType.WARNING)
                        .notify(project)
                }
            }
        }

        val content: JComponent = panel {
            if (physicalIos) {
                row {
                    comment("On a physical ${device!!.name}, Dockside can open links. Appearance, text size, language, location, " +
                        "permissions and Face ID are changed in the device's Settings app: Apple's tools change them on simulators only.", maxLineLength = 60)
                }
            }
            if (!physicalIos) group("Display") {
                row("Appearance:") {
                    segmentedButton(Appearance.entries) { text = it.name.lowercase().replaceFirstChar(Char::uppercase) }
                        .whenItemSelected { apply("the appearance") { settings.setAppearance(it) } }
                }
                row("Text size:") {
                    comboBox(DefaultComboBoxModel(TextSize.entries.toTypedArray()), textListCellRenderer { it?.label })
                        .applyToComponent { selectedItem = TextSize.M }
                        .whenItemSelectedFromUi { apply("the text size") { settings.setTextSize(it) } }
                }
                if (ios) {
                    row {
                        checkBox("Increase contrast").onChanged { box -> apply("contrast") { settings.setIncreaseContrast(box.isSelected) } }
                    }
                }
                row {
                    checkBox("Clean status bar (9:41, full battery)").onChanged { box -> apply("the status bar") { settings.setCleanStatusBar(box.isSelected) } }
                }
            }
            if (!physicalIos) group("Locale and location") {
                row("Language:") {
                    val field = textField().columns(COLUMNS_SHORT).text("en-US")
                    button("Apply") { apply("the language") { settings.setLocale(field.component.text.trim()) } }
                }
                row("Location:") {
                    val presets = DeviceSettingsService.LOCATION_PRESETS
                    comboBox(presets.map { it.name }).whenItemSelectedFromUi { name ->
                        val preset = presets.first { it.name == name }
                        apply("the location") { settings.setLocation(preset.latitude, preset.longitude) }
                    }
                }
            }
            if (!physicalIos) group("Permissions") {
                row {
                    val permission = comboBox(AppPermission.entries.filter { if (ios) it.iosService != null || it == AppPermission.NOTIFICATIONS else it.androidPermissions.isNotEmpty() }, textListCellRenderer { it?.label })
                    for (action in PermissionAction.entries) {
                        button(action.name.lowercase().replaceFirstChar(Char::uppercase)) {
                            val selected = permission.component.selectedItem as AppPermission
                            apply("the ${selected.label} permission") { settings.setPermission(selected, action) }
                        }
                    }
                }
            }
            if (!physicalIos && !androidPhone) group(if (ios) "Face ID" else "Fingerprint") {
                row {
                    val what = if (ios) "Face ID enrollment" else "fingerprint enrollment"
                    button("Enroll") { apply(what) { settings.setBiometricEnrolled(true) } }
                    button("Unenroll") { apply(what) { settings.setBiometricEnrolled(false) } }
                    button("Matching scan") { apply("the biometric scan") { settings.biometricScan(true) } }
                    button("Failing scan") { apply("the biometric scan") { settings.biometricScan(false) } }
                }
            }
            group(if (physicalIos) "Links" else "Clipboard and links") {
                if (!physicalIos) row {
                    button("Send clipboard to device") {
                        val text = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)
                        if (!text.isNullOrEmpty()) apply("the clipboard") { settings.pasteToDevice(text) }
                    }
                    button("Send files to device…") {
                        val chosen = FileChooser.chooseFiles(FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor().withTitle("Send Files to the Device"), project, null)
                        DeviceDrop.send(project, scope, chosen.map { java.io.File(it.path) }) { WindowManager.getInstance().getStatusBar(project)?.info = it }
                    }
                    button("Copy device clipboard") {
                        scope.launch {
                            val text = runCatching { settings.readClipboard() }.getOrElse {
                                NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                                    .createNotification("Could not read the device clipboard", it.message ?: it.toString(), NotificationType.WARNING)
                                    .notify(project)
                                return@launch
                            }
                            withContext(Dispatchers.EDT) {
                                if (text.isEmpty()) {
                                    WindowManager.getInstance().getStatusBar(project)?.info = "The device clipboard holds no text"
                                } else {
                                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                                    WindowManager.getInstance().getStatusBar(project)?.info = "Copied the device clipboard (${text.length} characters)"
                                }
                            }
                        }
                    }
                }
                row("Open URL:") {
                    val field = textField().align(AlignX.FILL)
                    button("Open") { apply("the URL") { settings.openUrl(field.component.text.trim()) } }
                }
            }
        }.apply { border = JBUI.Borders.empty(8, 12) }

        JBPopupFactory.getInstance().createComponentPopupBuilder(content, null)
            .setTitle("Device Settings")
            .setMovable(true)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .createPopup()
            .show(anchor)
    }
}
