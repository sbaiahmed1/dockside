package dev.dockside.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNullableProperty
import com.intellij.ui.layout.selectedValueIs
import dev.dockside.project.BuildMode
import dev.dockside.project.RnProjectDetector
import dev.dockside.project.DocksideSettings
import javax.swing.DefaultComboBoxModel

/** Settings | Tools | Dockside. */
class DocksideConfigurable(private val project: Project) : BoundConfigurable("Dockside") {
    override fun createPanel(): DialogPanel {
        val state = DocksideSettings.getInstance(project).state
        val detected = RnProjectDetector.detect(project)
        return panel {
            group("App") {
                row("App folder:") {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("React Native App Folder"), project)
                        .bindText(state::appRoot)
                        .align(AlignX.FILL)
                        .comment("Leave empty to detect it. Detected: ${detected?.root?.path ?: "none"}")
                }
                lateinit var combo: javax.swing.JComboBox<BuildMode>
                row("Build with:") {
                    combo = comboBox(DefaultComboBoxModel(BuildMode.entries.toTypedArray()), com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.label })
                        .bindItem(state::buildMode.toNullableProperty())
                        .component
                }
                rowsRange {
                    row("iOS build command:") {
                        textField().bindText(state::customIosBuild).align(AlignX.FILL)
                            .comment("Must print the path of the built .app as its last line. DOCKSIDE_DEVICE_ID is set.")
                    }
                    row("Android build command:") {
                        textField().bindText(state::customAndroidBuild).align(AlignX.FILL)
                            .comment("Must print the path of the built .apk as its last line.")
                    }
                }.visibleIf(combo.selectedValueIs(BuildMode.CUSTOM))
            }
            group("Bundler") {
                row("Metro port:") {
                    intTextField(0..65535).bindIntText(state::metroPort)
                        .comment("0 = automatic: reuses this project's bundler if one is already running (ports 8081-8181), " +
                            "otherwise starts one on a free port. Several projects can run side by side.")
                }
            }
            group("Builds") {
                row {
                    checkBox("Skip native builds when nothing native changed").bindSelected(state::useFingerprintCache)
                        .comment("Uses @expo/fingerprint (works for bare React Native too).")
                }
                row("Fingerprint command:") {
                    textField().bindText(state::customFingerprint).align(AlignX.FILL)
                        .comment("Optional. Its last output line is used as the fingerprint. DOCKSIDE_PLATFORM is ios or android.")
                }
            }
            group("Debugging") {
                row {
                    checkBox("Attach the JavaScript debugger when the app starts").bindSelected(state::autoAttachDebugger)
                }
            }
        }
    }
}
