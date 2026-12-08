package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.preview.PreviewCapture
import dev.dockside.preview.PreviewService
import dev.dockside.preview.RegisteredPreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.Image
import java.awt.image.BufferedImage
import javax.swing.DefaultListModel
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The Previews tab: the app's previews, their props as a form (edited live), the preview matrix, and
 * visual regression against saved pictures.
 */
class PreviewsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = PreviewService.getInstance(project)
    private val capture = PreviewCapture.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val model = DefaultListModel<RegisteredPreview>()
    private val list = JBList(model)
    private val controls = JPanel(BorderLayout())
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val results = DefaultListModel<PreviewCapture.Comparison>()

    /** The matrix, baseline or tour running now, which Stop ends. */
    private var task: kotlinx.coroutines.Job? = null

    /** Runs [block] as the one long task; stopping it says so in the status line. */
    private fun long(block: suspend () -> Unit) {
        if (task?.isActive == true) return
        task = uiScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                status.text = "Stopped. The device's settings and route were put back."
                throw e
            }
        }
    }

    private abstract inner class LongAction(text: String, description: String, icon: javax.swing.Icon?, private val needsSelection: Boolean = false) :
        DumbAwareAction(text, description, icon) {
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = task?.isActive != true && (!needsSelection || list.selectedValue != null)
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    init {
        Disposer.register(parent, this)
        watch()
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksidePreviews", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "List the previews the app registered", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
            add(object : DumbAwareAction("Show on Device", "Show the selected preview on the device", AllIcons.Actions.Execute) {
                override fun actionPerformed(e: AnActionEvent) {
                    val p = list.selectedValue ?: return
                    uiScope.launch {
                        service.show(p)
                        showControls(p)
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = list.selectedValue != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : LongAction("Preview Matrix", "The selected preview in light and dark, largest text, narrow and landscape", AllIcons.Actions.PreviewDetails, needsSelection = true) {
                override fun actionPerformed(e: AnActionEvent) {
                    val p = list.selectedValue ?: return
                    long {
                        val shots = capture.matrix(p) { status.text = it }
                        status.text = ""
                        if (shots.isNotEmpty()) ImageDialog(project, "Preview Matrix: ${p.title}", capture.grid(shots)).show()
                    }
                }
            })
            addSeparator()
            add(object : LongAction("Previews: Save Baseline", "Capture every preview and keep the pictures (.dockside/previews) to compare with later", AllIcons.Actions.MenuSaveall) {
                override fun actionPerformed(e: AnActionEvent) {
                    long {
                        val n = capture.saveBaseline { status.text = it }
                        status.text = "Saved $n pictures in ${capture.baselineDir()?.path}"
                    }
                }
            })
            add(object : LongAction("Previews: Compare with Baseline", "Capture every preview again and show those that changed", AllIcons.Actions.Diff) {
                override fun actionPerformed(e: AnActionEvent) {
                    long {
                        val compared = capture.compare { status.text = it }
                        results.clear()
                        compared.sortedByDescending { it.changedShare }.forEach(results::addElement)
                        status.text = "${compared.count { it.changed }} of ${compared.size} previews changed"
                    }
                }
            })
            addSeparator()
            // The tour is in its own menu, so its buttons are not mistaken for the previews' ones.
            add(DefaultActionGroup.createPopupGroup { "Screen Tour" }.apply {
                templatePresentation.icon = AllIcons.Actions.ListFiles
                templatePresentation.description = "Visit every route of the app in light and dark mode, to catch screens that changed"
                add(object : LongAction("Save Baseline", "Visit every route in light and dark mode and keep the pictures (.dockside/tour) to compare with later", AllIcons.Actions.MenuSaveall) {
                    override fun actionPerformed(e: AnActionEvent) {
                        long {
                            val tour = dev.dockside.preview.ScreenTour.getInstance(project)
                            val stops = tour.saveBaseline { status.text = it }
                            results.clear()
                            stops.filter { it.problem != null }.forEach { results.addElement(PreviewCapture.Comparison(it.label, 1.0, null, problem = it.problem)) }
                            val skipped = tour.plan().second
                            status.text = "Saved ${stops.count { it.image != null }} pictures of ${stops.map { it.route }.distinct().size} routes in ${tour.baselineDir()?.path}" +
                                (if (skipped.isNotEmpty()) "; left out (they take parameters): ${skipped.joinToString()}" else "") +
                                (dev.dockside.preview.ScreenTour.redirectSummary(stops.mapNotNull { it.problem })?.let { ". $it" } ?: "")
                        }
                    }
                })
                add(object : LongAction("Compare with Baseline", "Visit every route again and show the screens that changed since the baseline", AllIcons.Actions.Diff) {
                    override fun actionPerformed(e: AnActionEvent) {
                        long {
                            val tour = dev.dockside.preview.ScreenTour.getInstance(project)
                            val compared = tour.compare { status.text = it }
                            results.clear()
                            compared.sortedByDescending { it.changedShare }.forEach(results::addElement)
                            val redirected = dev.dockside.preview.ScreenTour.redirectSummary(compared.mapNotNull { it.problem })
                            status.text = "${compared.count { it.changed }} of ${compared.size} screens changed (double-click one to see what changed)" +
                                (redirected?.let { ". $it" } ?: "")
                        }
                    }
                })
            })
            addSeparator()
            add(object : DumbAwareAction("Stop", "Stop the matrix, baseline or tour running now; the device is put back as it was", AllIcons.Actions.Suspend) {
                override fun actionPerformed(e: AnActionEvent) {
                    task?.cancel()
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = task?.isActive == true
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        list.emptyText.text = "No previews"
        list.cellRenderer = javax.swing.ListCellRenderer<RegisteredPreview> { _, p, _, selected, _ ->
            JBLabel("${p.title}  ${p.location?.let { "· ${java.io.File(it.file).name}:${it.line}" }.orEmpty()}").apply {
                border = JBUI.Borders.empty(2, 6)
                isOpaque = selected
                if (selected) {
                    background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
                    foreground = com.intellij.util.ui.UIUtil.getListSelectionForeground(true)
                }
            }
        }
        list.addListSelectionListener { if (!it.valueIsAdjusting) list.selectedValue?.let { p -> uiScope.launch { showControls(p) } } }
        val resultList = JBList(results).apply {
            emptyText.text = "Compare with Baseline lists the previews here"
            cellRenderer = javax.swing.ListCellRenderer<PreviewCapture.Comparison> { _, c, _, selected, _ ->
                val what = when {
                    c.problem != null -> c.problem
                    c.baselineMissing -> "no baseline picture"
                    c.changed -> "changed: ${"%.2f".format(c.changedShare * 100)}% of pixels"
                    else -> "unchanged"
                }
                JBLabel("${if (c.changed) "⚠" else "✓"} ${c.preview}: $what").apply {
                    border = JBUI.Borders.empty(2, 6)
                    toolTipText = text
                    isOpaque = selected
                    if (selected) background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
                }
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    if (e.clickCount == 2) selectedValue?.diff?.let { ImageDialog(project, "Changes: ${selectedValue.preview} (red)", it).show() }
                }
            })
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JBSplitter(false, 0.35f).apply {
                firstComponent = JBScrollPane(list)
                secondComponent = JBSplitter(true, 0.55f).apply {
                    firstComponent = JBScrollPane(controls)
                    secondComponent = JBScrollPane(resultList)
                }
            }, BorderLayout.CENTER)
        })
    }

    fun refresh() {
        uiScope.launch {
            val before = list.selectedValue
            val all = runCatching { service.list() }.getOrDefault(emptyList())
            model.clear()
            all.forEach(model::addElement)
            status.text = if (all.isEmpty()) emptyReason() else ""
            // The same preview selected again (its id changes when its line moves): its form rebuilt.
            val again = before?.let { b ->
                all.firstOrNull { it.id == b.id }
                    ?: all.firstOrNull { it.title == b.title && it.location?.file == b.location?.file }
            }
            if (again != null) {
                list.setSelectedValue(again, true)
                showControls(again)
            } else if (before != null) {
                controls.removeAll()
                controls.revalidate()
                controls.repaint()
            }
        }
    }

    /**
     * Refreshes when the app (re)connects, and when a file with previews is saved: Fast Refresh then
     * registers its previews again, and their props may have changed.
     */
    private fun watch() {
        uiScope.launch {
            dev.dockside.runtime.RuntimeBridge.getInstance(project).state.collect { state ->
                if (state is dev.dockside.runtime.BridgeState.Connected) {
                    kotlinx.coroutines.delay(1500)
                    refresh()
                }
            }
        }
        project.messageBus.connect(this).subscribe(com.intellij.openapi.vfs.VirtualFileManager.VFS_CHANGES, object : com.intellij.openapi.vfs.newvfs.BulkFileListener {
            override fun after(events: List<com.intellij.openapi.vfs.newvfs.events.VFileEvent>) {
                val files = (0 until model.size()).mapNotNull { model.get(it).location?.file }.toSet()
                if (events.none { it.path in files }) return
                uiScope.launch {
                    // Time for Fast Refresh to run the file again.
                    kotlinx.coroutines.delay(1500)
                    refresh()
                }
            }
        })
    }

    /** Why the list is empty: the app is not running, or it registers no previews (and how to add one). */
    private fun emptyReason(): String {
        val running = dev.dockside.runtime.RuntimeBridge.getInstance(project).state.value is dev.dockside.runtime.BridgeState.Connected
        if (!running) return "The app is not running: press Run App, then Refresh."
        val root = (dev.dockside.project.AppRunner.getInstance(project).app ?: dev.dockside.project.RnProjectDetector.detect(project.dockside))?.root
        val installed = root != null && java.io.File(root, "node_modules/dockside-preview").exists()
        return if (installed) "The app registers no previews: call preview(<MyComponent />) in a component's file, then Refresh."
        else "This app has no previews yet: add the dockside-preview package and call preview(<MyComponent />) in a component's file, then Refresh."
    }

    /** The preview's props as a form: each edit is applied to the preview on the device. */
    private suspend fun showControls(preview: RegisteredPreview) {
        val props = try {
            service.props(preview)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.intellij.openapi.diagnostic.logger<PreviewsPanel>().info("Could not read the props of ${preview.title}", e)
            emptyList()
        }
        // Another preview was selected meanwhile: its form wins.
        if (list.selectedValue != null && list.selectedValue.id != preview.id) return
        val form = FormBuilder.createFormBuilder()
        for (prop in props) {
            val shown = (prop.value as? JsonPrimitive)?.content
            val field: JComponent = when {
                !prop.editable -> JBLabel(if (prop.set) shown ?: prop.value.toString() else "not set")
                prop.type == "boolean" -> JBCheckBox().apply {
                    isSelected = shown == "true"
                    addActionListener { set(preview, prop.name, JsonPrimitive(isSelected)) }
                }
                prop.choices.isNotEmpty() -> com.intellij.openapi.ui.ComboBox((listOf("") + prop.choices).toTypedArray()).apply {
                    selectedItem = shown.orEmpty()
                    addActionListener {
                        val choice = selectedItem as? String
                        set(preview, prop.name, if (choice.isNullOrEmpty()) kotlinx.serialization.json.JsonNull else JsonPrimitive(choice))
                    }
                }
                else -> JBTextField(if (prop.value is kotlinx.serialization.json.JsonNull) "" else shown ?: prop.value.toString()).apply {
                    if (!prop.set) emptyText.text = "not set"
                    addActionListener {
                        val value = when {
                            text.isEmpty() && !prop.set -> kotlinx.serialization.json.JsonNull
                            prop.type == "number" -> text.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(text)
                            prop.type == "object" || prop.type == "array" -> runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
                            else -> JsonPrimitive(text)
                        }
                        set(preview, prop.name, value)
                    }
                }
            }
            // Declared but not set by the preview: its default, as the component's code gives it.
            val note = if (prop.set) "" else if (prop.value is kotlinx.serialization.json.JsonNull) ", not set" else ", default ${prop.value}"
            form.addLabeledComponent("${prop.name} (${prop.type}$note)", field)
        }
        controls.removeAll()
        controls.add(JBLabel(if (props.isEmpty()) "  This preview has no props." else "  Props of ${preview.title} (Enter applies a change):"), BorderLayout.NORTH)
        controls.add(form.panel, BorderLayout.CENTER)
        controls.revalidate()
        controls.repaint()
    }

    private fun set(preview: RegisteredPreview, name: String, value: kotlinx.serialization.json.JsonElement) {
        uiScope.launch { service.setProps(preview, mapOf(name to value)) }
    }

    override fun dispose() = uiScope.cancel()

    /** An image in a dialog, scaled to fit. */
    class ImageDialog(project: Project, title: String, private val image: BufferedImage) : DialogWrapper(project) {
        init {
            this.title = title
            init()
        }

        override fun createCenterPanel(): JComponent {
            val maxW = 1400
            val scale = minOf(1.0, maxW.toDouble() / image.width, 800.0 / image.height)
            val shown = if (scale < 1) image.getScaledInstance((image.width * scale).toInt(), (image.height * scale).toInt(), Image.SCALE_SMOOTH) else image
            return JBScrollPane(JBLabel(ImageIcon(shown)))
        }
    }
}
