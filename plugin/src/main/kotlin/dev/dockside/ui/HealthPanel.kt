package dev.dockside.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.health.HealthService
import dev.dockside.health.HealthService.Doctor
import dev.dockside.health.HealthService.Targets
import dev.dockside.health.HealthService.Upgrade
import dev.dockside.health.UpgradeAssistant
import dev.dockside.host.getInstance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel

/**
 * Ship › Health: Expo Doctor, and upgrading Expo or React Native. Every newer version is listed at
 * its newest patch, the next one picked (Expo upgrades one SDK at a time); its changes are shown
 * before anything is written.
 */
class HealthPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val service = HealthService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())

    private val versions = JBLabel().apply { font = JBFont.label().asBold() }

    private val doctorButton = JButton("Run Expo Doctor").apply { addActionListener { service.runDoctor() } }
    private val doctorStatus = JBLabel()
    private val doctorOutput = output(12)

    private val checkButton = JButton("Check for Newer Versions").apply { addActionListener { service.checkVersions() } }
    private val targetsStatus = JBLabel()
    private val targetModel = DefaultListModel<UpgradeAssistant.Target>()
    private var expo = true
    private val targetList: JBList<UpgradeAssistant.Target> = JBList(targetModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 6
        cellRenderer = object : ColoredListCellRenderer<UpgradeAssistant.Target>() {
            override fun customizeCellRenderer(list: javax.swing.JList<out UpgradeAssistant.Target>, value: UpgradeAssistant.Target, index: Int, selected: Boolean, hasFocus: Boolean) {
                append(if (expo) "SDK ${value.series}" else "React Native ${value.series}", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("   ${value.version}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                value.reactNative?.let { append("  ·  React Native $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                if (value.recommended) append("   recommended: the next one", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, UIUtil.getLabelSuccessForeground()))
                if (value.latest) append("   latest", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
            }
        }
        addListSelectionListener { reviewButton.isEnabled = selectedValue != null && !busy() }
    }
    private val reviewButton: JButton = JButton("Review Upgrade").apply {
        isEnabled = false
        addActionListener { targetList.selectedValue?.let { service.plan(it.version) } }
    }

    private val planTitle = JBLabel().apply { font = JBFont.label().asBold() }
    private val planTable = JBTable(DefaultTableModel(arrayOf("Package", "Now", "After the upgrade"), 0)).apply {
        setShowGrid(false)
        isStriped = true
        tableHeader.reorderingAllowed = false
        setDefaultEditor(Any::class.java, null)
    }
    private val planNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val diffLink = ActionLink("Show the package.json diff") { currentPlan()?.let(::showDiff) }
    private val notesLink = ActionLink("Release notes") { currentPlan()?.let { BrowserUtil.browse(it.notes) } }
    private val nativeLink = ActionLink("React Native's template changes") { currentPlan()?.let(::showNativeDiff) }
    private val applyButton = JButton("Apply and Install").apply { addActionListener { currentPlan()?.let(service::apply) } }
    private val cancelButton = JButton("Cancel").apply { addActionListener { service.cancelPlan() } }
    private val planPanel = JPanel(VerticalLayout(JBUI.scale(6)))

    private val installStatus = JBLabel()
    private val installOutput = output(14)

    init {
        Disposer.register(parent, this)
        val content = JPanel(VerticalLayout(JBUI.scale(10))).apply {
            border = JBUI.Borders.empty(10, 12)
            add(versions)
            add(section("Expo Doctor", "Expo's own checks of the project: package versions for the SDK, app config, native modules. Runs npx expo-doctor (downloaded the first time)."))
            add(row(doctorButton, doctorStatus))
            add(scroll(doctorOutput))
            add(section("Upgrade", "Every newer version, each at its newest patch. The next one is picked: Expo recommends going one SDK at a time. Nothing changes until you apply."))
            add(row(checkButton, targetsStatus))
            add(JBScrollPane(targetList).apply { preferredSize = JBUI.size(420, 150) })
            add(row(reviewButton))
            planPanel.apply {
                add(planTitle)
                add(JBScrollPane(planTable).apply { preferredSize = JBUI.size(420, 160) })
                add(planNote)
                add(row(diffLink, notesLink, nativeLink))
                add(row(applyButton, cancelButton))
            }
            add(planPanel)
            add(installStatus)
            add(scroll(installOutput))
        }
        add(JBScrollPane(content).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)

        versions.text = service.versions()?.let { v ->
            listOfNotNull(v.expo?.let { "Expo SDK $it" }, v.reactNative?.let { "React Native $it" }).joinToString("  ·  ")
        } ?: "No React Native app found in this project."
        uiScope.launch { service.doctor.collect(::showDoctor) }
        uiScope.launch { service.targets.collect(::showTargets) }
        uiScope.launch { service.upgrade.collect(::showUpgrade) }
        uiScope.launch {
            service.output.collect { text ->
                installOutput.text = text
                installOutput.caretPosition = text.length
                installOutput.parent?.parent?.isVisible = text.isNotEmpty()
            }
        }
        // Opening the tab looks for newer versions (a quick request to npm); Expo Doctor waits to be asked.
        if (service.targets.value == Targets.Idle) service.checkVersions()
    }

    private fun showDoctor(state: Doctor) {
        doctorButton.isEnabled = state != Doctor.Running
        val scroll = doctorOutput.parent.parent
        when (state) {
            Doctor.Idle -> { doctorStatus.text = ""; doctorStatus.icon = null; scroll.isVisible = false }
            Doctor.Running -> { doctorStatus.text = "Running…"; doctorStatus.icon = com.intellij.ui.AnimatedIcon.Default.INSTANCE; scroll.isVisible = false }
            Doctor.NotExpo -> { doctorStatus.text = "This is not an Expo project."; doctorStatus.icon = AllIcons.General.Information; scroll.isVisible = false }
            is Doctor.Done -> {
                doctorStatus.text = state.report.summary
                doctorStatus.icon = if (state.report.passed) AllIcons.General.InspectionsOK else AllIcons.General.Warning
                doctorOutput.text = state.report.output
                doctorOutput.caretPosition = 0
                scroll.isVisible = true
            }
        }
        revalidate()
    }

    private fun showTargets(state: Targets) {
        checkButton.isEnabled = state != Targets.Loading
        targetModel.clear()
        when (state) {
            Targets.Idle -> targetsStatus.text = ""
            Targets.Loading -> targetsStatus.text = "Looking for newer versions…"
            is Targets.Failed -> targetsStatus.text = state.message
            is Targets.Loaded -> {
                expo = state.expo
                val what = if (state.expo) "Expo SDK" else "React Native"
                targetsStatus.text = if (state.targets.isEmpty()) "$what ${state.current} is the newest release." else "${state.targets.size} newer than $what ${state.current}:"
                state.targets.forEach(targetModel::addElement)
                targetList.selectedIndex = state.targets.indexOfFirst { it.recommended }
            }
        }
        targetList.parent.parent.isVisible = targetModel.size() > 0
        reviewButton.isVisible = targetModel.size() > 0
        reviewButton.isEnabled = targetList.selectedValue != null && !busy()
        revalidate()
    }

    private fun showUpgrade(state: Upgrade) {
        val plan = currentPlan()
        planPanel.isVisible = state is Upgrade.Ready
        if (plan != null && state is Upgrade.Ready) {
            planTitle.text = "Upgrading to ${plan.target}: ${plan.changes.size} change(s) in package.json"
            val model = planTable.model as DefaultTableModel
            model.rowCount = 0
            plan.changes.forEach { model.addRow(arrayOf(it.name, it.from, it.to)) }
            planNote.text = "Then npm install" + (if (state.expo) " and npx expo install --fix" else "") + " run here; the next Run rebuilds the app." +
                (if (plan.nativeDiff != null) " The ios and android folders are kept by hand: apply React Native's template changes to them too." else "")
            nativeLink.isVisible = plan.nativeDiff != null
        }
        installStatus.icon = null
        installStatus.text = when (state) {
            is Upgrade.Planning -> "Working out the changes for ${state.target}…"
            is Upgrade.Failed -> state.message
            is Upgrade.Installing -> { installStatus.icon = com.intellij.ui.AnimatedIcon.Default.INSTANCE; "Installing ${state.plan.target}…" }
            is Upgrade.Installed -> {
                installStatus.icon = if (state.ok) AllIcons.General.InspectionsOK else AllIcons.General.Error
                if (state.ok) "Upgraded to ${state.plan.target}. The next Run rebuilds the app (native code changed)." else "The install failed: see its output below. package.json is already changed (Undo in the editor puts it back)."
            }
            else -> ""
        }
        installStatus.isVisible = installStatus.text.isNotEmpty()
        reviewButton.isEnabled = targetList.selectedValue != null && !busy()
        revalidate()
    }

    private fun busy() = service.upgrade.value.let { it is Upgrade.Planning || it is Upgrade.Installing }

    private fun currentPlan(): UpgradeAssistant.Plan? = when (val s = service.upgrade.value) {
        is Upgrade.Ready -> s.plan
        else -> null
    }

    private fun showDiff(plan: UpgradeAssistant.Plan) {
        val (before, after) = service.packageJsonChange(plan) ?: return
        val factory = DiffContentFactory.getInstance()
        DiffManager.getInstance().showDiff(project, SimpleDiffRequest("Upgrade to ${plan.target}: package.json", factory.create(before), factory.create(after), "Now", "After the upgrade"))
    }

    private fun showNativeDiff(plan: UpgradeAssistant.Plan) {
        val diff = plan.nativeDiff ?: return
        OpenFileDescriptor(project, LightVirtualFile("react-native-template-${plan.target}.diff", PlainTextFileType.INSTANCE, diff)).navigate(true)
    }

    private fun section(title: String, help: String): JComponent = JPanel(VerticalLayout(JBUI.scale(2))).apply {
        border = JBUI.Borders.emptyTop(6)
        add(JBLabel(title).apply { font = JBFont.h4() })
        add(JBLabel("<html>$help</html>").apply { foreground = UIUtil.getContextHelpForeground() })
    }

    private fun row(vararg components: JComponent): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply { components.forEach(::add) }

    private fun output(rows: Int) = JBTextArea(rows, 80).apply {
        isEditable = false
        font = JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12))
    }

    private fun scroll(area: JBTextArea) = JBScrollPane(area).apply { isVisible = false; preferredSize = JBUI.size(420, area.rows * 18) }

    override fun dispose() {
        uiScope.cancel()
    }
}
