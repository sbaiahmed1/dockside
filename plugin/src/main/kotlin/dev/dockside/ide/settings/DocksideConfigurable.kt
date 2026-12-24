package dev.dockside.ide.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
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
import dev.dockside.host.dockside
import dev.dockside.mcp.AgentSetup
import dev.dockside.mcp.ClaudeSetup
import dev.dockside.core.settings.BuildMode
import dev.dockside.project.RnProjectDetector
import dev.dockside.ide.DocksideSettings
import java.awt.datatransfer.StringSelection
import javax.swing.DefaultComboBoxModel

/** Settings | Tools | Dockside. */
class DocksideConfigurable(private val project: Project) : BoundConfigurable("Dockside") {
    override fun createPanel(): DialogPanel {
        val state = DocksideSettings.getInstance(project).state
        val detected = RnProjectDetector.detect(project.dockside)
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
            group("Recordings") {
                row {
                    checkBox("Show touches").bindSelected(state::showTouchesInRecordings)
                }
                row {
                    checkBox("Shorten the parts where nothing moves").bindSelected(state::shortenStillParts)
                        .comment("To one second each. The instant replay keeps its length.")
                }
            }
            group("AI Agents") {
                val launch = ClaudeSetup.launch(ClaudeSetup.node(project.dockside))
                val command = ClaudeSetup.claudeCodeCommand(launch).joinToString(" ") { if (it.contains(' ')) "'$it'" else it }
                lateinit var result: javax.swing.JLabel
                fun add(what: () -> Result<String>) {
                    result.text = "Adding…"
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val outcome = what()
                        ApplicationManager.getApplication().invokeLater({
                            result.text = "<html>" + com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(
                                outcome.getOrElse { it.message ?: "It didn't work." },
                            ).replace("\n", "<br>") + "</html>"
                        }, ModalityState.any())
                    }
                }
                row {
                    text("Claude and other MCP clients use Dockside's tools (see and drive the device, run the app, read its logs and network traffic) " +
                        "through the ${ClaudeSetup.PACKAGE} package. It finds the project from the folder the agent works in. WebStorm must be open.")
                }
                row {
                    button("Add to Claude Code") { add { ClaudeSetup.addToClaudeCode(launch) } }
                    button("Add to Claude Desktop") { add { ClaudeSetup.addToClaudeDesktop(launch) } }
                }
                // The other agents this Mac has, two on a row: the names are long.
                AgentSetup.found().chunked(2).forEach { agents ->
                    row {
                        agents.forEach { agent ->
                            button("Add to ${agent.label}") { add { agent.add(launch) } }.applyToComponent { toolTipText = "Changes ${agent.config()} and keeps a copy of the old one" }
                        }
                    }
                }
                row {
                    result = label("").component
                }
                row("Or run:") {
                    textField().align(AlignX.FILL).applyToComponent { text = command; isEditable = false }
                    button("Copy") { CopyPasteManager.getInstance().setContents(StringSelection(command)) }
                }.rowComment("Other MCP clients: start ${launch.display()}")
            }
        }
    }
}
