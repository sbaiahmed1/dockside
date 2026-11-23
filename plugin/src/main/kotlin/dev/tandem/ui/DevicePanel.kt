package dev.tandem.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBUI
import dev.tandem.device.DeviceDescriptor
import dev.tandem.device.DeviceManager
import dev.tandem.device.DevicePlatform
import dev.tandem.device.DeviceSession
import dev.tandem.device.HardwareButton
import dev.tandem.device.Orientation
import dev.tandem.device.SessionStatus
import dev.tandem.device.TouchPoint
import dev.tandem.inspector.InspectedComponent
import dev.tandem.inspector.Inspection
import dev.tandem.inspector.InspectorService
import dev.tandem.project.AppRunner
import dev.tandem.renders.RenderOutlineService
import dev.tandem.router.RouterService
import dev.tandem.preview.PreviewService
import dev.tandem.project.MetroService
import dev.tandem.project.MetroState
import dev.tandem.project.RunState
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.JList
import javax.swing.JPanel

/** The device side of the Tandem window: device picker, hardware controls and the live screen. */
class DevicePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val manager = DeviceManager.getInstance(project)
    private val runner = AppRunner.getInstance(project)
    private val statusLabel = JBLabel().apply {
        border = JBUI.Borders.empty(3, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var orientation = Orientation.PORTRAIT
    private var updatingCombo = false

    private val deviceCombo = ComboBox<DeviceDescriptor>().apply {
        renderer = object : ColoredListCellRenderer<DeviceDescriptor>() {
            override fun customizeCellRenderer(list: JList<out DeviceDescriptor>, value: DeviceDescriptor?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) {
                    append("Select a device", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    return
                }
                icon = TandemIcons.Phone
                append(value.name)
                append("  ${value.osVersion}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                if (value.running) append("  ● running", SimpleTextAttributes.GRAY_SMALL_ATTRIBUTES)
            }
        }
        addActionListener {
            if (updatingCombo) return@addActionListener
            val device = selectedItem as? DeviceDescriptor ?: return@addActionListener
            if (device.id != manager.selected.value?.id) {
                orientation = Orientation.PORTRAIT
                manager.select(device)
            }
        }
    }

    private val flavors = dev.tandem.project.FlavorService.getInstance(project)
    private var updatingFlavors = false

    /** The app's flavours (APP_ENV=int / qua / prd…); hidden when it has none. */
    private val flavorCombo = ComboBox<String>().apply {
        isVisible = false
        renderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                value ?: return
                append(value)
                if (value == flavors.flavors.value?.default) append("  default", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        addActionListener {
            if (updatingFlavors) return@addActionListener
            val name = selectedItem as? String ?: return@addActionListener
            if (name != flavors.selectedName.value) {
                flavors.select(name)
                statusLabel.text = "Flavour $name: Run App builds and starts it (the bundler restarts with it)."
            }
        }
    }

    private fun showFlavors(found: dev.tandem.project.Flavors?) {
        updatingFlavors = true
        try {
            flavorCombo.removeAllItems()
            found?.flavors?.forEach { flavorCombo.addItem(it.name) }
            flavorCombo.selectedItem = flavors.selectedName.value
            flavorCombo.isVisible = found != null
            flavorCombo.toolTipText = found?.let { f ->
                val variable = f.variable?.let { "$it=<flavour>" } ?: "the build profile's variables"
                "<html>Flavour: Run App sets $variable for the build, the app config and the bundler.<br>Found in ${f.sources.joinToString(", ")}.</html>"
            }
        } finally {
            updatingFlavors = false
        }
    }

    val screen = DeviceScreen(
        onTouch = { event ->
            // Taps reach a mirrored device through MirrorService (by element).
            manager.input(mirror = false) { it.touch(event) }
            dev.tandem.testing.MirrorService.getInstance(project).onTouch(event)
            dev.tandem.testing.FlowRecorder.getInstance(project).onTouch(event)
        },
        onKey = { key ->
            manager.input { it.key(key) }
            dev.tandem.testing.FlowRecorder.getInstance(project).onKey(key)
        },
        onViewportChanged = { w, h -> manager.session.value?.setViewportSize(w, h) },
    )

    /** Inspect Element on: the next click on the device picks an element (Styles' Pick on Device). */
    fun startInspect() {
        setInspect(true)
        statusLabel.text = "Click an element on the device."
    }

    init {
        Disposer.register(parent, this)
        DeviceWindow.register(project, this)
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 6)
            add(deviceCombo, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.emptyLeft(6)
                add(flavorCombo, BorderLayout.CENTER)
            }, BorderLayout.EAST)
        }
        uiScope.launch { flavors.flavors.collect { showFlavors(it) } }
        uiScope.launch { flavors.selectedName.collect { name -> if (name != null && flavorCombo.selectedItem != name) showFlavors(flavors.flavors.value) } }
        uiScope.launch(Dispatchers.IO) { flavors.refresh() }
        val toolbar = ActionManager.getInstance().createActionToolbar("TandemDevice", createActions(), true)
        toolbar.targetComponent = this
        val top = JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(toolbar.component, BorderLayout.CENTER)
        }
        installInspector()
        installRenderOutlines()
        setToolbar(top)
        val screens = JPanel(java.awt.GridLayout(1, 1, JBUI.scale(8), 0)).apply { add(screen) }
        setContent(JPanel(BorderLayout()).apply {
            add(createUrlBar(), BorderLayout.NORTH)
            add(screens, BorderLayout.CENTER)
            add(statusLabel, BorderLayout.SOUTH)
        })
        // A mirrored second device, shown to the right; it gets the same input as the main screen.
        val mirrorScreen = DeviceScreen(onTouch = {}, onKey = {}, onViewportChanged = { w, h -> manager.mirror.value?.setViewportSize(w, h) }).apply {
            interactive = false
            toolTipText = "Mirrored: taps and typing on the left screen are sent here too"
        }
        uiScope.launch {
            var frames: kotlinx.coroutines.Job? = null
            manager.mirror.collect { session ->
                frames?.cancel()
                screens.removeAll()
                screens.add(screen)
                if (session != null) {
                    (screens.layout as java.awt.GridLayout).columns = 2
                    screens.add(mirrorScreen)
                    frames = launch { session.frames.collect { mirrorScreen.frame = it } }
                } else {
                    (screens.layout as java.awt.GridLayout).columns = 1
                    mirrorScreen.frame = null
                }
                screens.revalidate()
                screens.repaint()
            }
        }
        subscribe()
        manager.refresh()
    }

    private fun installInspector() {
        val inspector = InspectorService.getInstance(project)
        // Outline the component selected in the Components tab.
        uiScope.launch {
            dev.tandem.components.ComponentTreeService.getInstance(project).highlight.collect { rect ->
                if (!screen.inspectMode) {
                    screen.highlight = rect?.let { toDisplayed(it) }
                    screen.repaint()
                }
            }
        }
        val hovers = kotlinx.coroutines.channels.Channel<TouchPoint>(kotlinx.coroutines.channels.Channel.CONFLATED)
        screen.onInspectHover = { hovers.trySend(it) }
        uiScope.launch {
            for (point in hovers) {
                val inspection = runCatching { inspector.inspectAt(point) }.getOrNull()
                if (screen.inspectMode) screen.highlight = inspection?.highlight?.let { toDisplayed(it) }
                // The Layout overlay shows the box model of what is under the pointer.
                dev.tandem.overlay.LayoutOverlayService.getInstance(project).hovered =
                    if (screen.inspectMode) inspection?.components?.firstOrNull { it.host && it.id != null }?.id else null
                kotlinx.coroutines.delay(60)
            }
        }
        screen.onInspectClick = { point, event ->
            uiScope.launch {
                val inspection = runCatching { inspector.inspectAt(point) }.getOrNull()
                if (inspection == null || inspection.components.isEmpty()) {
                    statusLabel.text = "No React component found there. Is the app running in development mode?"
                    return@launch
                }
                screen.highlight = inspection.highlight?.let { toDisplayed(it) }
                // Its style in the Styles tab: the native view picked.
                // The innermost component: its first native view is the one under the pointer.
                (inspection.components.firstOrNull { it.host && it.id != null } ?: inspection.components.firstOrNull { it.id != null })?.id
                    ?.let { dev.tandem.style.StyleService.getInstance(project).select(it) }
                // Reveal the picked component in the Components tab.
                (inspection.primary ?: inspection.components.firstOrNull())?.id?.let {
                    dev.tandem.components.ComponentTreeService.getInstance(project).reveal(it)
                }
                if (event.isPopupTrigger || event.button == java.awt.event.MouseEvent.BUTTON3) {
                    showHierarchy(inspection, event)
                } else {
                    val target = inspection.primary
                    if (target == null || !inspector.open(target)) {
                        statusLabel.text = "No source location for ${inspection.components.firstOrNull()?.name}."
                    }
                    setInspect(false)
                }
            }
        }
    }

    /** Back, home and an editable route field with the app's known routes. */
    private fun createUrlBar(): JPanel {
        val router = RouterService.getInstance(project)
        val field = ComboBox<String>().apply {
            isEditable = true
            toolTipText = "Current route. Type a path (e.g. /explore) or a deep link and press Enter."
        }
        val editor = field.editor.editorComponent as javax.swing.JTextField
        var updating = false
        field.addActionListener { e ->
            if (updating) return@addActionListener
            if (e.actionCommand == "comboBoxEdited" || e.actionCommand == "comboBoxChanged" && field.isPopupVisible.not()) {
                (field.selectedItem as? String)?.let(router::open)
            }
        }
        fun iconButton(icon: javax.swing.Icon, tooltip: String, run: () -> Unit) =
            javax.swing.JButton(icon).apply {
                toolTipText = tooltip
                isBorderPainted = false
                isContentAreaFilled = false
                addActionListener { run() }
            }
        val back = iconButton(AllIcons.Actions.Back, "Navigate back") { router.back() }
        val home = iconButton(TandemIcons.Home, "Go to the first route") {
            router.routes.value.firstOrNull()?.let(router::open) ?: router.open("/")
        }
        uiScope.launch {
            combine(router.current, router.routes) { current, routes -> current to routes }.collectLatest { (current, routes) ->
                updating = true
                try {
                    val text = current?.display.orEmpty()
                    field.model = javax.swing.DefaultComboBoxModel(routes.toTypedArray())
                    if (!editor.hasFocus()) editor.text = text
                    back.isEnabled = current?.canGoBack ?: false
                } finally {
                    updating = false
                }
            }
        }
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 6)
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply { add(back); add(home) }, BorderLayout.WEST)
            add(field, BorderLayout.CENTER)
        }
    }

    private fun installRenderOutlines() {
        val renders = RenderOutlineService.getInstance(project)
        val outlineColor = com.intellij.ui.JBColor(java.awt.Color(0xE5_6A_1F), java.awt.Color(0xF0_8A_4B))
        val a11y = dev.tandem.a11y.AccessibilityService.getInstance(project)
        val layout = dev.tandem.overlay.LayoutOverlayService.getInstance(project)
        val animations = dev.tandem.overlay.AnimationService.getInstance(project)
        val design = dev.tandem.overlay.DesignOverlayService.getInstance(project)
        screen.overlayPainter = { g, r ->
            if (layout.enabled.value) OverlayPainters.paintLayout(g, r, layout.overlay.value)
            if (animations.touchesShown.value) {
                val minimum = if (manager.selected.value?.platform == DevicePlatform.ANDROID) 48.0 else 44.0
                OverlayPainters.paintTouchAreas(g, r, animations.areas.value, minimum)
            }
            paintAccessibilityIssues(g, r, a11y)
            for ((outline, alpha) in renders.visible()) {
                val x = (r.x + outline.rect.x * r.width).toInt()
                val y = (r.y + outline.rect.y * r.height).toInt()
                val w = (outline.rect.width * r.width).toInt().coerceAtLeast(2)
                val h = (outline.rect.height * r.height).toInt().coerceAtLeast(2)
                val c = outlineColor
                g.color = java.awt.Color(c.red, c.green, c.blue, (alpha * 230).toInt())
                g.stroke = java.awt.BasicStroke(com.intellij.ui.scale.JBUIScale.scale(1.5f))
                g.drawRect(x, y, w, h)
                if (w > 40 && h > 12) {
                    g.font = com.intellij.util.ui.JBUI.Fonts.miniFont()
                    val label = "${outline.name} ×${outline.count}"
                    val fm = g.fontMetrics
                    g.fillRect(x, y, fm.stringWidth(label) + 6, fm.height)
                    g.color = java.awt.Color(255, 255, 255, (alpha * 255).toInt())
                    g.drawString(label, x + 3, y + fm.ascent)
                }
            }
        }
        uiScope.launch {
            kotlinx.coroutines.flow.combine(a11y.outlined, a11y.result) { on, result -> on to result }.collect { screen.repaint() }
        }
        uiScope.launch { combine(layout.enabled, layout.overlay) { _, _ -> }.collect { screen.repaint() } }
        uiScope.launch { combine(animations.touchesShown, animations.areas) { _, _ -> }.collect { screen.repaint() } }
        uiScope.launch { design.shown.collect { screen.design = it } }
        // Repaint while outlines fade out.
        val timer = javax.swing.Timer(33) { if (renders.enabled.value) screen.repaint() }
        uiScope.launch {
            renders.enabled.collect { on -> if (on) timer.start() else { timer.stop(); screen.repaint() } }
        }
        com.intellij.openapi.util.Disposer.register(this) { timer.stop() }
    }

    /** Dashed boxes around every accessibility issue, colored by severity. */
    private fun paintAccessibilityIssues(g: java.awt.Graphics2D, r: java.awt.Rectangle, a11y: dev.tandem.a11y.AccessibilityService) {
        if (!a11y.outlined.value) return
        val issues = a11y.result.value?.issues ?: return
        val dash = java.awt.BasicStroke(com.intellij.ui.scale.JBUIScale.scale(1.5f), java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10f,
            floatArrayOf(com.intellij.ui.scale.JBUIScale.scale(4f), com.intellij.ui.scale.JBUIScale.scale(3f)), 0f)
        for (issue in issues) {
            val f = issue.frame ?: continue
            g.color = when (issue.severity) {
                dev.tandem.a11y.IssueSeverity.ERROR -> com.intellij.ui.JBColor(0xE0392B, 0xF0605A)
                dev.tandem.a11y.IssueSeverity.WARNING -> com.intellij.ui.JBColor(0xE67E22, 0xF2A045)
                dev.tandem.a11y.IssueSeverity.INFO -> com.intellij.ui.JBColor(0x3574F0, 0x548AF7)
            }
            g.stroke = dash
            g.drawRect((r.x + f.x * r.width).toInt(), (r.y + f.y * r.height).toInt(),
                (f.width * r.width).toInt().coerceAtLeast(2), (f.height * r.height).toInt().coerceAtLeast(2))
        }
    }

    private fun setInspect(on: Boolean) {
        screen.inspectMode = on
        if (!on) dev.tandem.overlay.LayoutOverlayService.getInstance(project).hovered = null
    }

    /** The app's frame is in its current orientation, so it maps straight onto the displayed image. */
    private fun toDisplayed(rect: dev.tandem.inspector.NormalizedRect) = rect

    private fun showHierarchy(inspection: Inspection, event: java.awt.event.MouseEvent) {
        val items = inspection.components.filter { it.location != null || !it.host }
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
            .createPopupChooserBuilder(items)
            .setTitle("Components")
            .setRenderer(object : ColoredListCellRenderer<InspectedComponent>() {
                override fun customizeCellRenderer(list: JList<out InspectedComponent>, value: InspectedComponent, index: Int, selected: Boolean, hasFocus: Boolean) {
                    append(value.name, if (value.host) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    value.location?.let { append("  ${java.io.File(it.file).name}:${it.line}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
                }
            })
            .setItemChosenCallback { component ->
                uiScope.launch {
                    InspectorService.getInstance(project).open(component)
                    setInspect(false)
                }
            }
            .createPopup()
            .show(com.intellij.ui.awt.RelativePoint(event))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun subscribe() {
        uiScope.launch {
            combine(manager.devices, manager.selected) { devices, selected -> devices to selected }.collectLatest { (devices, selected) ->
                updatingCombo = true
                try {
                    deviceCombo.removeAllItems()
                    devices.forEach { deviceCombo.addItem(it) }
                    deviceCombo.selectedItem = devices.firstOrNull { it.id == selected?.id }
                } finally {
                    updatingCombo = false
                }
            }
        }
        uiScope.launch {
            manager.session.flatMapLatest { session -> session?.frames ?: flowOf(null) }.conflate().collect { frame ->
                screen.frame = frame
            }
        }
        uiScope.launch {
            val status = manager.session.flatMapLatest { session -> session?.status ?: flowOf(null) }
            combine(status, manager.session, manager.activity, manager.problems, manager.devices) { st, session, activity, problems, devices ->
                Snapshot(st, session, activity, problems, devices.isEmpty())
            }.collectLatest { render(it) }
        }
        uiScope.launch {
            combine(runner.state, MetroService.getInstance(project).state, dev.tandem.overlay.AnimationService.getInstance(project).clock) { run, metro, clock -> Triple(run, metro, clock) }.collectLatest { (run, metro, clock) ->
                val runText = when (run) {
                    RunState.Idle -> null
                    is RunState.Working -> run.step
                    is RunState.Launched -> "Running ${run.appId ?: "app"}"
                    is RunState.Failed -> run.message
                }
                val metroText = when (metro) {
                    MetroState.Stopped -> null
                    is MetroState.Starting -> "Bundler starting on :${metro.port}"
                    is MetroState.Running -> "Bundler on :${metro.port}"
                    is MetroState.Failed -> metro.message
                }
                val clockText = when {
                    clock.paused -> "Animations paused"
                    clock.speed != 1.0 -> "Animations at ${dev.tandem.ui.AnimationsPanel.speedLabel(clock.speed)}"
                    else -> null
                }
                statusLabel.text = listOfNotNull(runText, metroText, clockText).joinToString("  ·  ")
                statusLabel.icon = when {
                    run is RunState.Failed || metro is MetroState.Failed -> AllIcons.General.Error
                    run is RunState.Working -> com.intellij.ui.AnimatedIcon.Default.INSTANCE
                    else -> null
                }
                statusLabel.toolTipText = statusLabel.text
            }
        }
    }

    private data class Snapshot(
        val status: SessionStatus?,
        val session: DeviceSession?,
        val activity: String?,
        val problems: List<String>,
        val noDevices: Boolean,
    )

    private fun render(s: Snapshot) {
        val session = s.session
        if (session != null) {
            screen.interactive = session.capabilities.interactive
            // Size hint for the stream, in case layout happened before the session existed.
            val scale = com.intellij.ui.scale.JBUIScale.sysScale(screen).toDouble()
            session.setViewportSize((screen.width * scale).toInt(), (screen.height * scale).toInt())
        }
        if (session == null) screen.frame = null
        screen.message = when {
            s.activity != null -> s.activity
            s.status is SessionStatus.Failed -> s.status.message
            s.status is SessionStatus.Starting -> "Connecting…"
            session == null && s.noDevices && s.problems.isNotEmpty() -> s.problems.joinToString("\n")
            session == null && s.noDevices -> "No simulators or emulators found."
            session == null -> "Select a device to start."
            else -> null
        }
    }

    private fun createActions(): DefaultActionGroup = DefaultActionGroup().apply {
        add(object : DumbAwareAction("Run App", "Build if native code changed, install and launch the app", AllIcons.Actions.Execute) {
            override fun actionPerformed(e: AnActionEvent) {
                runner.run()
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.selected.value != null && !runner.isRunning
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(action("Rebuild and Run App", AllIcons.Actions.Compile) { runner.run(forceRebuild = true) })
        add(object : DumbAwareAction("Stop", "Cancel the build and stop the bundler", AllIcons.Actions.Suspend) {
            override fun actionPerformed(e: AnActionEvent) {
                runner.cancel()
                MetroService.getInstance(project).stop()
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = runner.isRunning || MetroService.getInstance(project).state.value !is MetroState.Stopped
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : com.intellij.openapi.actionSystem.ToggleAction(
            "Inspect Element", "Hover the device to highlight components, click to open the source", TandemIcons.Inspect,
        ) {
            override fun isSelected(e: AnActionEvent) = screen.inspectMode
            override fun setSelected(e: AnActionEvent, state: Boolean) = setInspect(state)
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : com.intellij.openapi.actionSystem.ToggleAction(
            "Show Re-renders", "Outline components as they re-render, with render counts", TandemIcons.Rerenders,
        ) {
            override fun isSelected(e: AnActionEvent) = RenderOutlineService.getInstance(project).enabled.value
            override fun setSelected(e: AnActionEvent, state: Boolean) = RenderOutlineService.getInstance(project).setEnabled(state)
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : com.intellij.openapi.actionSystem.ToggleAction(
            "Show Layout", "Outline every view, and show the margin, border, padding and gaps of the element chosen in Styles or under the pointer in Inspect mode", TandemIcons.Layout,
        ) {
            override fun isSelected(e: AnActionEvent) = dev.tandem.overlay.LayoutOverlayService.getInstance(project).enabled.value
            override fun setSelected(e: AnActionEvent, state: Boolean) = dev.tandem.overlay.LayoutOverlayService.getInstance(project).setEnabled(state)
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : com.intellij.openapi.actionSystem.ToggleAction(
            "Show Touch Areas", "Show what answers touches: Gesture Handler gestures and touchables, with their hitSlop", TandemIcons.TouchAreas,
        ) {
            override fun isSelected(e: AnActionEvent) = dev.tandem.overlay.AnimationService.getInstance(project).touchesShown.value
            override fun setSelected(e: AnActionEvent, state: Boolean) = dev.tandem.overlay.AnimationService.getInstance(project).showTouchAreas(state)
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : DumbAwareAction("Back to App", "Close the component preview", TandemIcons.ClosePreview) {
            override fun actionPerformed(e: AnActionEvent) {
                uiScope.launch { PreviewService.getInstance(project).close() }
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isVisible = PreviewService.getInstance(project).open.value != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(DefaultActionGroup.createPopupGroup { "Color Vision" }.apply {
            templatePresentation.icon = AllIcons.General.InspectionsEye
            templatePresentation.description = "Show the screen as people with color blindness or low vision see it"
            for (mode in ColorVision.Mode.entries) {
                add(object : com.intellij.openapi.actionSystem.ToggleAction(mode.label, mode.description, null) {
                    override fun isSelected(e: AnActionEvent) = screen.vision == mode
                    override fun setSelected(e: AnActionEvent, state: Boolean) {
                        screen.vision = if (state) mode else ColorVision.Mode.NORMAL
                    }
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                })
            }
        })
        add(action("Reload JavaScript", TandemIcons.ReloadJs) { runner.reload() })
        add(action("Open Dev Menu", TandemIcons.DevMenu) { runner.openDevMenu() })
        addSeparator()
        RecordingActions.create(project, uiScope).forEach(::add)
        add(object : com.intellij.openapi.actionSystem.ToggleAction("Mirror to Another Device", "Show a second device next to this one, with taps and typing sent to both", AllIcons.Actions.SplitVertically) {
            override fun isSelected(e: AnActionEvent) = manager.mirror.value != null
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (!state) {
                    manager.stopMirror()
                    return
                }
                val others = manager.devices.value.filter { it.id != manager.selected.value?.id && (it.running || it.platform != manager.selected.value?.platform) }
                if (others.isEmpty()) {
                    statusLabel.text = "No other device to mirror to."
                    return
                }
                com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
                    .createPopupChooserBuilder(others)
                    .setTitle("Mirror To")
                    .setRenderer(com.intellij.ui.SimpleListCellRenderer.create("") { "${it.name} · ${it.platform.displayName}${if (it.running) "" else " (boots it)"}" })
                    .setItemChosenCallback { device ->
                        uiScope.launch {
                            statusLabel.text = "Starting ${device.name}…"
                            runCatching { manager.startMirror(device) }
                                .onSuccess { statusLabel.text = "Mirroring to ${device.name}: taps and typing go to both devices." }
                                .onFailure { statusLabel.text = "Could not mirror to ${device.name}: ${it.message}" }
                        }
                    }
                    .createPopup()
                    .showUnderneathOf(e.inputEvent?.component ?: screen)
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : com.intellij.openapi.actionSystem.ToggleAction("Record Test", "Record taps, swipes and typing on the device as a Maestro flow", AllIcons.Debugger.Db_set_breakpoint) {
            override fun isSelected(e: AnActionEvent) = dev.tandem.testing.FlowRecorder.getInstance(project).recording.value
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                val recorder = dev.tandem.testing.FlowRecorder.getInstance(project)
                if (state) {
                    recorder.start()
                    statusLabel.text = "Recording a test: use the app on the device panel, then stop."
                    return
                }
                recorder.stop()
                if (recorder.steps.value.isEmpty()) {
                    statusLabel.text = "Nothing was recorded."
                    return
                }
                val name = com.intellij.openapi.ui.Messages.showInputDialog(project, "Name of the flow (saved in .maestro/):", "Save Test", null, "flow", null) ?: return
                val file = recorder.save(name) ?: return
                com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)?.let {
                    com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true)
                }
                statusLabel.text = "Saved ${file.name} (${recorder.steps.value.size} steps)."
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction("Run Test…", "Play a Maestro flow (.maestro/*.yaml) on the device", AllIcons.Actions.RunAll) {
            override fun actionPerformed(e: AnActionEvent) {
                val recorder = dev.tandem.testing.FlowRecorder.getInstance(project)
                val dir = recorder.flowsDir()?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) }
                val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor("yaml")
                val chosen = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, dir) ?: return
                uiScope.launch {
                    val result = recorder.run(recorder.parse(String(chosen.contentsToByteArray()))) { statusLabel.text = "Running ${chosen.name}: $it" }
                    statusLabel.text = if (result.passed) "${chosen.name} passed (${result.log.size} steps)." else "${chosen.name} failed: ${result.log.last()}"
                }
            }
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.session.value != null
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        add(object : DumbAwareAction("Device Settings", "Appearance, text size, locale, location, permissions, biometrics", TandemIcons.DeviceSettings) {
            override fun actionPerformed(e: AnActionEvent) {
                val component = e.inputEvent?.component ?: screen
                DeviceSettingsPopup.show(project, uiScope, com.intellij.ui.awt.RelativePoint.getSouthWestOf(component as javax.swing.JComponent))
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.selected.value?.running == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(action("Refresh Devices", TandemIcons.RefreshDevices) { manager.refresh() })
        addSeparator()
        add(buttonAction(HardwareButton.HOME, TandemIcons.Home))
        add(buttonAction(HardwareButton.BACK, TandemIcons.Back))
        add(buttonAction(HardwareButton.APP_SWITCH, TandemIcons.RecentApps))
        add(object : DumbAwareAction("Rotate", "Rotate the device", TandemIcons.Rotate) {
            override fun actionPerformed(e: AnActionEvent) {
                orientation = orientation.next()
                val target = orientation
                manager.input { it.rotate(target) }
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.session.value?.capabilities?.rotation == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(buttonAction(HardwareButton.LOCK, TandemIcons.Lock))
        add(buttonAction(HardwareButton.VOLUME_DOWN, TandemIcons.VolumeDown))
        add(buttonAction(HardwareButton.VOLUME_UP, TandemIcons.VolumeUp))
        addSeparator()
        add(object : DumbAwareAction("Shut Down Device", "Shut down the selected device", TandemIcons.Power) {
            override fun actionPerformed(e: AnActionEvent) {
                manager.shutdownSelected()
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.selected.value?.running == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
    }

    private fun buttonAction(button: HardwareButton, icon: javax.swing.Icon): AnAction =
        object : DumbAwareAction(button.label, "Press ${button.label}", icon) {
            override fun actionPerformed(e: AnActionEvent) {
                manager.input { it.button(button) }
                dev.tandem.testing.FlowRecorder.getInstance(project).onButton(button)
            }

            override fun update(e: AnActionEvent) {
                val caps = manager.session.value?.capabilities
                e.presentation.isVisible = caps == null || button in caps.buttons
                e.presentation.isEnabled = caps != null && button in caps.buttons
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

    private fun action(text: String, icon: javax.swing.Icon, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, null, icon) {
            override fun actionPerformed(e: AnActionEvent) = run()
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

    override fun dispose() {
        DeviceWindow.unregister(project, this)
        uiScope.cancel()
    }
}
