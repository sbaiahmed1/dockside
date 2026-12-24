package dev.dockside.ui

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
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceSession
import dev.dockside.device.HardwareButton
import dev.dockside.device.SessionStatus
import dev.dockside.device.TouchPoint
import dev.dockside.host.getInstance
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.Inspection
import dev.dockside.inspector.InspectorService
import dev.dockside.project.AppRunner
import dev.dockside.renders.RenderOutlineService
import dev.dockside.router.RouterService
import dev.dockside.preview.PreviewService
import dev.dockside.project.MetroService
import dev.dockside.project.MetroState
import dev.dockside.project.RunState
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

/** The device side of the Dockside window: device picker, hardware controls and the live screen. */
class DevicePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val manager = DeviceManager.getInstance(project)
    private val runner = AppRunner.getInstance(project)
    private val statusLabel = JBLabel().apply {
        // A narrow panel cuts it.
        addPropertyChangeListener("text") { toolTipText = text }
        border = JBUI.Borders.empty(3, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var updatingCombo = false

    private val deviceCombo = ComboBox<DeviceDescriptor>().apply {
        renderer = object : ColoredListCellRenderer<DeviceDescriptor>() {
            override fun customizeCellRenderer(list: JList<out DeviceDescriptor>, value: DeviceDescriptor?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) {
                    append("Select a device", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    return
                }
                icon = DocksideIcons.Phone
                append(value.name)
                append("  ${value.osVersion}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                if (value.running) append("  ● running", SimpleTextAttributes.GRAY_SMALL_ATTRIBUTES)
            }
        }
        addActionListener {
            if (updatingCombo) return@addActionListener
            val device = selectedItem as? DeviceDescriptor ?: return@addActionListener
            // Picking the selected device again starts it when it was shut down.
            if (device.id != manager.selected.value?.id || !manager.isStarted) {
                manager.select(device)
            }
        }
    }

    private val flavors = dev.dockside.project.FlavorService.getInstance(project)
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

    private fun showFlavors(found: dev.dockside.project.Flavors?) {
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
            dev.dockside.testing.MirrorService.getInstance(project).onTouch(event)
            dev.dockside.testing.FlowRecorder.getInstance(project).onTouch(event)
            dev.dockside.timeline.TimelineService.getInstance(project).onTouch(event)
        },
        onKey = { key ->
            manager.input(mirror = false) { it.key(key) }
            dev.dockside.testing.MirrorService.getInstance(project).onKey(key)
            dev.dockside.testing.FlowRecorder.getInstance(project).onKey(key)
            dev.dockside.timeline.TimelineService.getInstance(project).onKey(key)
        },
        onViewportChanged = { w, h -> manager.setViewport(w, h) },
    )

    /** Inspect Element on: the next click on the device picks an element (Styles' Pick on Device). */
    fun startInspect() {
        setInspect(true)
        statusLabel.text = "Click an element on the device."
    }

    /** Where popups opened from the ⋯ menu are anchored: the menu's own item is gone once it closes. */
    private lateinit var appBarComponent: javax.swing.JComponent

    init {
        Disposer.register(parent, this)
        DeviceWindow.register(project, this)
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
        DeviceEditAction.install(screen, this, uiScope, settings::edit) { statusLabel.text = it }
        DeviceDrop.install(project, screen, this, uiScope) { statusLabel.text = it }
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
        // Two short rows instead of one long one: the app, then the screen.
        val appBar = ActionManager.getInstance().createActionToolbar("DocksideDevice", appActions(), true)
        appBar.targetComponent = this
        appBarComponent = appBar.component
        val screenBar = ActionManager.getInstance().createActionToolbar("DocksideDeviceScreen", screenActions(), true)
        screenBar.targetComponent = this
        val top = JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(JPanel(java.awt.GridLayout(2, 1)).apply {
                add(appBar.component)
                add(screenBar.component)
            }, BorderLayout.CENTER)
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
        // Under the mirrored screen when it no longer shows what the main one does.
        val syncLabel = com.intellij.ui.components.JBLabel(com.intellij.icons.AllIcons.General.Warning)
        val syncBar = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isVisible = false
            add(syncLabel)
            add(com.intellij.ui.components.ActionLink("Resync") { dev.dockside.testing.MirrorService.getInstance(project).resync() })
        }
        val mirrorPane = JPanel(BorderLayout()).apply {
            add(mirrorScreen, BorderLayout.CENTER)
            add(syncBar, BorderLayout.SOUTH)
        }
        uiScope.launch {
            var frames: kotlinx.coroutines.Job? = null
            var syncWatch: kotlinx.coroutines.Job? = null
            manager.mirror.collect { session ->
                frames?.cancel()
                syncWatch?.cancel()
                screens.removeAll()
                screens.add(screen)
                if (session != null) {
                    // Connect to the mirrored app now, so the first tap already goes by component.
                    val mirroring = dev.dockside.testing.MirrorService.getInstance(project) // connects to the mirrored app and warms both up
                    (screens.layout as java.awt.GridLayout).columns = 2
                    screens.add(mirrorPane)
                    frames = launch { session.frames.collect { mirrorScreen.frame = it } }
                    syncWatch = launch {
                        mirroring.sync.collect { state ->
                            val out = state as? dev.dockside.testing.MirrorSync.OutOfSync
                            syncLabel.text = out?.let { "Out of sync: ${it.reason}" }
                            syncLabel.toolTipText = out?.reason
                            syncBar.isVisible = out != null
                            mirrorPane.revalidate()
                        }
                    }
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
        // Inspect mode is the service's, so agents can switch it too.
        uiScope.launch { inspector.mode.collect { applyInspect(it) } }
        uiScope.launch {
            inspector.shown.collect { rect -> if (rect != null && screen.inspectMode) screen.highlight = toDisplayed(rect) }
        }
        // Outline the component selected in the Components tab.
        uiScope.launch {
            dev.dockside.components.ComponentTreeService.getInstance(project).highlight.collect { rect ->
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
                val inspection = runCatching { inspector.inspectAt(point, nativeMaxAgeMillis = 1_500) }.getOrNull()
                if (screen.inspectMode) screen.highlight = inspection?.highlight?.let { toDisplayed(it) }
                // The Layout overlay shows the box model of what is under the pointer.
                dev.dockside.overlay.LayoutOverlayService.getInstance(project).hovered =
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
                    ?.let { dev.dockside.style.StyleService.getInstance(project).select(it) }
                // Reveal the picked component in the Components tab.
                (inspection.primary ?: inspection.components.firstOrNull())?.id?.let {
                    dev.dockside.components.ComponentTreeService.getInstance(project).reveal(it)
                }
                if (event.isPopupTrigger || event.button == java.awt.event.MouseEvent.BUTTON3) {
                    showHierarchy(inspection, event)
                } else {
                    val target = inspection.primary
                    if (target == null || !inspector.open(target)) {
                        statusLabel.text = if (inspection.native && target != null) {
                            "${inspection.components.first().name} is native UI, opened by ${target.name}, whose source could not be opened."
                        } else if (inspection.native) {
                            "${inspection.components.first().name} is native UI: no React component draws it, and Dockside could not tell what opened it."
                        } else {
                            "No source location for ${inspection.components.firstOrNull()?.name}."
                        }
                    } else if (inspection.native) {
                        statusLabel.text = "${inspection.components.first().name} is native UI, opened by ${target.name}."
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
        val home = iconButton(DocksideIcons.Home, "Go to the first route") {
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
        val a11y = dev.dockside.a11y.AccessibilityService.getInstance(project)
        val layout = dev.dockside.overlay.LayoutOverlayService.getInstance(project)
        val animations = dev.dockside.overlay.AnimationService.getInstance(project)
        val design = dev.dockside.overlay.DesignOverlayService.getInstance(project)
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
    private fun paintAccessibilityIssues(g: java.awt.Graphics2D, r: java.awt.Rectangle, a11y: dev.dockside.a11y.AccessibilityService) {
        if (!a11y.outlined.value) return
        val issues = a11y.result.value?.issues ?: return
        val dash = java.awt.BasicStroke(com.intellij.ui.scale.JBUIScale.scale(1.5f), java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10f,
            floatArrayOf(com.intellij.ui.scale.JBUIScale.scale(4f), com.intellij.ui.scale.JBUIScale.scale(3f)), 0f)
        for (issue in issues) {
            val f = issue.frame ?: continue
            g.color = when (issue.severity) {
                dev.dockside.a11y.IssueSeverity.ERROR -> com.intellij.ui.JBColor(0xE0392B, 0xF0605A)
                dev.dockside.a11y.IssueSeverity.WARNING -> com.intellij.ui.JBColor(0xE67E22, 0xF2A045)
                dev.dockside.a11y.IssueSeverity.INFO -> com.intellij.ui.JBColor(0x3574F0, 0x548AF7)
            }
            g.stroke = dash
            g.drawRect((r.x + f.x * r.width).toInt(), (r.y + f.y * r.height).toInt(),
                (f.width * r.width).toInt().coerceAtLeast(2), (f.height * r.height).toInt().coerceAtLeast(2))
        }
    }

    private fun setInspect(on: Boolean) = InspectorService.getInstance(project).setMode(on)

    private fun applyInspect(on: Boolean) {
        screen.inspectMode = on
        if (!on) dev.dockside.overlay.LayoutOverlayService.getInstance(project).hovered = null
    }

    /** The app's frame is in its current orientation, so it maps straight onto the displayed image. */
    private fun toDisplayed(rect: dev.dockside.inspector.NormalizedRect) = rect

    private fun showHierarchy(inspection: Inspection, event: java.awt.event.MouseEvent) {
        // Native UI: its element stays at the top (grayed, no source), what opened it below.
        val items = inspection.components.filterIndexed { i, it -> it.location != null || !it.host || (inspection.native && i == 0) }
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
            combine(runner.state, MetroService.getInstance(project).state, dev.dockside.overlay.AnimationService.getInstance(project).clock) { run, metro, clock -> Triple(run, metro, clock) }.collectLatest { (run, metro, clock) ->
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
                    clock.speed != 1.0 -> "Animations at ${dev.dockside.ui.AnimationsPanel.speedLabel(clock.speed)}"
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
            manager.setViewport((screen.width * scale).toInt(), (screen.height * scale).toInt())
        }
        if (session == null) screen.frame = null
        screen.message = when {
            s.activity != null -> s.activity
            s.status is SessionStatus.Failed -> s.status.message
            s.status is SessionStatus.Starting -> "Connecting…"
            session == null && s.noDevices && s.problems.isNotEmpty() -> s.problems.joinToString("\n")
            session == null && s.noDevices -> "No simulators or emulators found."
            // One platform listed, the other not: say why it is missing.
            session == null && s.problems.isNotEmpty() -> "Select a device to start.\n\n" + s.problems.joinToString("\n")
            session == null -> "Select a device to start."
            else -> null
        }
    }

    /** The first toolbar row: the app (run, stop, reload) and the device's menus. */
    private fun appActions(): DefaultActionGroup = DefaultActionGroup().apply {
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
        add(action("Reload JavaScript", DocksideIcons.ReloadJs) { runner.reload() })
        add(action("Open Dev Menu", DocksideIcons.DevMenu) { runner.openDevMenu() })
        add(object : DumbAwareAction("Back to App", "Close the component preview", DocksideIcons.ClosePreview) {
            override fun actionPerformed(e: AnActionEvent) {
                uiScope.launch { PreviewService.getInstance(project).close() }
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isVisible = PreviewService.getInstance(project).open.value != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        add(object : DumbAwareAction("Device Settings", "Appearance, text size, locale, location, permissions, biometrics", DocksideIcons.DeviceSettings) {
            override fun actionPerformed(e: AnActionEvent) {
                val component = e.inputEvent?.component ?: screen
                DeviceSettingsPopup.show(project, uiScope, com.intellij.ui.awt.RelativePoint.getSouthWestOf(component as javax.swing.JComponent))
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.selected.value?.running == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(DefaultActionGroup.createPopupGroup { "More" }.apply {
            templatePresentation.icon = AllIcons.Actions.More
            templatePresentation.description = "Mirror, tests, hardware buttons, shut down"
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
                    // Opened from the ⋯ menu: show it once that menu has closed, under the toolbar
                    // (anchoring to the menu item put it on a popup that was going away, so it got no clicks).
                    javax.swing.SwingUtilities.invokeLater { com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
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
                        .showUnderneathOf(if (::appBarComponent.isInitialized && appBarComponent.isShowing) appBarComponent else screen) }
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : com.intellij.openapi.actionSystem.ToggleAction("Record Test", "Record taps, swipes and typing on the device as a Maestro flow", AllIcons.Debugger.Db_set_breakpoint) {
                override fun isSelected(e: AnActionEvent) = dev.dockside.testing.FlowRecorder.getInstance(project).recording.value
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    val recorder = dev.dockside.testing.FlowRecorder.getInstance(project)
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
                    statusLabel.text = "Saved ${file.name} (${recorder.steps.value.size} steps)." + dev.dockside.testing.Flow(null, recorder.steps.value).warning?.let { " $it" }.orEmpty()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Run Test…", "Play a Maestro flow (.maestro/*.yaml) on the device", AllIcons.Actions.RunAll) {
                override fun actionPerformed(e: AnActionEvent) {
                    val recorder = dev.dockside.testing.FlowRecorder.getInstance(project)
                    val dir = recorder.flowsDir()?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) }
                    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor("yaml")
                    val chosen = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, dir) ?: return
                    uiScope.launch {
                        val result = recorder.run(dev.dockside.testing.FlowYaml.read(String(chosen.contentsToByteArray()))) { statusLabel.text = "Running ${chosen.name}: $it" }
                        statusLabel.text = if (result.passed) "${chosen.name} passed (${result.log.size} steps)." else "${chosen.name} failed: ${result.log.last()}"
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = manager.session.value != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
            add(buttonAction(HardwareButton.LOCK, DocksideIcons.Lock))
            add(buttonAction(HardwareButton.VOLUME_DOWN, DocksideIcons.VolumeDown))
            add(buttonAction(HardwareButton.VOLUME_UP, DocksideIcons.VolumeUp))
            add(action("Refresh Devices", DocksideIcons.RefreshDevices) { manager.refresh() })
            addSeparator()
            add(object : DumbAwareAction("Shut Down Device", "Shut down the selected device", DocksideIcons.Power) {
                override fun actionPerformed(e: AnActionEvent) {
                    val device = manager.selected.value ?: return
                    if (device.running) manager.shutdownSelected() else manager.select(device)
                }

                override fun update(e: AnActionEvent) {
                    val device = manager.selected.value
                    e.presentation.isEnabled = device != null
                    val off = device != null && !device.running
                    e.presentation.text = if (off) "Start Device" else "Shut Down Device"
                    e.presentation.description = if (off) "Start the selected device" else "Shut down the selected device"
                }

                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
        })
    }

    /** The second toolbar row: working on the screen (inspect, overlays, capture) and the device's own buttons. */
    private fun screenActions(): DefaultActionGroup = DefaultActionGroup().apply {
        add(object : com.intellij.openapi.actionSystem.ToggleAction(
            "Inspect Element", "Hover the device to highlight components, click to open the source", DocksideIcons.Inspect,
        ) {
            override fun isSelected(e: AnActionEvent) = InspectorService.getInstance(project).mode.value
            override fun setSelected(e: AnActionEvent, state: Boolean) = setInspect(state)
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(DefaultActionGroup.createPopupGroup { "Overlays" }.apply {
            templatePresentation.icon = DocksideIcons.Layout
            templatePresentation.description = "Layout, re-renders, touch areas and colour vision drawn over the screen"
            add(object : com.intellij.openapi.actionSystem.ToggleAction(
                "Show Layout", "Outline every view, and show the margin, border, padding and gaps of the element chosen in Styles or under the pointer in Inspect mode", DocksideIcons.Layout,
            ) {
                override fun isSelected(e: AnActionEvent) = dev.dockside.overlay.LayoutOverlayService.getInstance(project).enabled.value
                override fun setSelected(e: AnActionEvent, state: Boolean) = dev.dockside.overlay.LayoutOverlayService.getInstance(project).setEnabled(state)
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : com.intellij.openapi.actionSystem.ToggleAction(
                "Show Re-renders", "Outline components as they re-render, with render counts", DocksideIcons.Rerenders,
            ) {
                override fun isSelected(e: AnActionEvent) = RenderOutlineService.getInstance(project).enabled.value
                override fun setSelected(e: AnActionEvent, state: Boolean) = RenderOutlineService.getInstance(project).setEnabled(state)
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : com.intellij.openapi.actionSystem.ToggleAction(
                "Show Touch Areas", "Show what answers touches: Gesture Handler gestures and touchables, with their hitSlop", DocksideIcons.TouchAreas,
            ) {
                override fun isSelected(e: AnActionEvent) = dev.dockside.overlay.AnimationService.getInstance(project).touchesShown.value
                override fun setSelected(e: AnActionEvent, state: Boolean) = dev.dockside.overlay.AnimationService.getInstance(project).showTouchAreas(state)
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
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
        })
        add(DefaultActionGroup.createPopupGroup { "Capture" }.apply {
            templatePresentation.icon = DocksideIcons.Screenshot
            templatePresentation.description = "Screenshot, screen recording and instant replay"
            RecordingActions.create(project, uiScope).forEach(::add)
        })
        // A recording in progress stays visible (its menu item says Stop Recording too).
        add(object : DumbAwareAction("Stop Recording", "Stop recording the device screen and save the video", DocksideIcons.StopRecording) {
            override fun actionPerformed(e: AnActionEvent) {
                RecordingActions.create(project, uiScope).first { it is com.intellij.openapi.actionSystem.ToggleAction }.let { record ->
                    (record as com.intellij.openapi.actionSystem.ToggleAction).setSelected(e, false)
                }
            }
            override fun update(e: AnActionEvent) {
                e.presentation.isVisible = dev.dockside.recording.RecordingService.getInstance(project).recording.value
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        add(buttonAction(HardwareButton.HOME, DocksideIcons.Home))
        add(buttonAction(HardwareButton.BACK, DocksideIcons.Back))
        add(buttonAction(HardwareButton.APP_SWITCH, DocksideIcons.RecentApps))
        add(foldActions())
        add(object : DumbAwareAction("Rotate", "Rotate the device", DocksideIcons.Rotate) {
            override fun actionPerformed(e: AnActionEvent) {
                manager.turn { it.next() }
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = manager.session.value?.capabilities?.rotation == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
    }

    /** For a foldable only. */
    private fun foldActions(): AnAction = object : com.intellij.openapi.actionSystem.ActionGroup() {
        // Made as the menu opens: a device selected while it is open is not the one that folds.
        override fun getChildren(e: AnActionEvent?): Array<AnAction> {
            val session = manager.session.value ?: return emptyArray()
            return arrayOf(foldAction("Closed", session, 0), foldAction("Half Open", session, 90), foldAction("Open", session, 180))
        }
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = manager.session.value?.unfolded?.value != null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
    }.apply {
        isPopup = true
        templatePresentation.text = "Fold"
        templatePresentation.description = "Fold or unfold the phone"
        templatePresentation.icon = DocksideIcons.Fold
    }

    private fun foldAction(name: String, session: dev.dockside.device.DeviceSession, angle: Int): AnAction = object : DumbAwareAction(name) {
        override fun actionPerformed(e: AnActionEvent) {
            uiScope.launch {
                try {
                    manager.fold(session, angle).await()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                        .createNotification("Could not fold the phone", e.message ?: e.toString(), com.intellij.notification.NotificationType.WARNING).notify(project)
                }
            }
        }
    }

    private fun buttonAction(button: HardwareButton, icon: javax.swing.Icon): AnAction =
        object : DumbAwareAction(button.label, "Press ${button.label}", icon) {
            override fun actionPerformed(e: AnActionEvent) {
                manager.input { it.button(button) }
                dev.dockside.testing.FlowRecorder.getInstance(project).onButton(button)
                dev.dockside.timeline.TimelineService.getInstance(project).note(dev.dockside.timeline.Lane.INPUT, "Button ${button.label}")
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
