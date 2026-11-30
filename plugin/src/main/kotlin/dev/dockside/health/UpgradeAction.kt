package dev.dockside.health

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.LightVirtualFile
import dev.dockside.project.AppRunner
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProjectDetector
import java.io.File

/** Tools → Upgrade Expo / React Native…: pick a version, review the changes, apply them. */
class UpgradeAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val app = AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project) ?: return
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Looking for newer versions", true) {
            override fun run(indicator: ProgressIndicator) {
                val expo = app.expoVersion
                val targets = if (expo != null) UpgradeAssistant.expoTargets(expo) else listOfNotNull(UpgradeAssistant.reactNativeLatest())
                ApplicationManager.getApplication().invokeLater { choose(project, app.root, expo != null, expo ?: app.reactNativeVersion, targets) }
            }
        })
    }

    private fun choose(project: Project, root: File, expo: Boolean, current: String?, targets: List<String>) {
        val what = if (expo) "Expo SDK" else "React Native"
        if (targets.isEmpty()) {
            Messages.showInfoMessage(project, "$what $current is the newest release.", "Upgrade")
            return
        }
        val target = Messages.showEditableChooseDialog("Upgrade $what $current to:", "Upgrade", null, targets.asReversed().toTypedArray(), targets.last(), null) ?: return
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Planning the upgrade to $target", true) {
            override fun run(indicator: ProgressIndicator) {
                val plan = if (expo) UpgradeAssistant.expoPlan(root, target) else UpgradeAssistant.reactNativePlan(root, target)
                ApplicationManager.getApplication().invokeLater { review(project, root, plan) }
            }
        })
    }

    /** Shows the package.json changes (and React Native's native template diff), then applies them. */
    private fun review(project: Project, root: File, plan: UpgradeAssistant.Plan?) {
        if (plan == null) {
            Messages.showErrorDialog(project, "The upgrade could not be planned (no network, or the version was not found).", "Upgrade")
            return
        }
        val pkgFile = File(root, "package.json")
        val before = pkgFile.readText()
        val after = UpgradeAssistant.applied(before, plan)
        val factory = DiffContentFactory.getInstance()
        DiffManager.getInstance().showDiff(project, SimpleDiffRequest("Upgrade to ${plan.target}: package.json", factory.create(before), factory.create(after), "Now", "After the upgrade"))
        plan.nativeDiff?.let { diff ->
            com.intellij.openapi.fileEditor.OpenFileDescriptor(project, LightVirtualFile("react-native-template-${plan.target}.diff", PlainTextFileType.INSTANCE, diff)).navigate(true)
        }
        val summary = plan.changes.joinToString("\n") { "${it.name}: ${it.from} → ${it.to}" }
        val answer = Messages.showYesNoDialog(project,
            "${plan.changes.size} change(s):\n$summary\n\nRelease notes: ${plan.notes}" +
                (plan.nativeDiff?.let { "\n\nThe native folders are kept by hand: apply React Native's template changes (opened in the editor) too." } ?: "") +
                "\n\nApply them to package.json and install?", "Upgrade to ${plan.target}", "Apply and Install", "Cancel", null)
        if (answer != Messages.YES) return
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(pkgFile) ?: return
        val document = FileDocumentManager.getInstance().getDocument(vf) ?: return
        WriteCommandAction.runWriteCommandAction(project, "Upgrade to ${plan.target}", null, { document.setText(after) })
        FileDocumentManager.getInstance().saveDocument(document)
        install(project, root)
    }

    private fun install(project: Project, root: File) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Installing the upgrade", true) {
            override fun run(indicator: ProgressIndicator) {
                val app = RnProjectDetector.detect(project) ?: return
                val commands = NodeCommands(project, app)
                val command = if (File(root, "node_modules/expo").isDirectory) "npm install && npx --yes expo install --fix" else "npm install"
                val output = CapturingProcessHandler(commands.shell(command, mapOf("EXPO_NO_TELEMETRY" to "1", "CI" to "1"))).runProcess(15 * 60_000)
                ApplicationManager.getApplication().invokeLater {
                    val text = (output.stdout + output.stderr).replace(Regex("\u001B\\[[0-9;]*m"), "").takeLast(4000)
                    if (output.exitCode == 0) Messages.showInfoMessage(project, "Installed. The next Run rebuilds the app (native code changed).\n\n$text", "Upgrade")
                    else Messages.showErrorDialog(project, text, "Upgrade: install failed")
                }
            }
        })
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
