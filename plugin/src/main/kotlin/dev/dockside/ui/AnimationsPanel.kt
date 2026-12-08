package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.host.getInstance
import dev.dockside.overlay.AnimationService
import dev.dockside.overlay.TouchArea
import dev.dockside.overlay.points
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JToggleButton

/**
 * The Animations tab: Reanimated's animations slowed down, paused and moved on frame by frame, and
 * the touch areas of Gesture Handler and React Native's touchables (drawn on the device too).
 */
class AnimationsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = AnimationService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val speedButtons = SPEEDS.associateWith { JToggleButton(speedLabel(it)) }
    private val pause = JButton("Pause", AllIcons.Actions.Pause)
    private val step = JButton("Next Frame", AllIcons.Actions.Play_forward).apply { toolTipText = "Move the paused animations on by one frame (1/60 s)" }
    private val step10 = JButton("+10 Frames").apply { toolTipText = "Move the paused animations on by ten frames" }
    private val reset = JButton("Normal", AllIcons.Actions.Rollback).apply { toolTipText = "Full speed, running" }
    private val slowNative = JBCheckBox("Slow Android's native animations too (screen transitions, native-driven Animated)", service.slowNative)
    private val touches = JBCheckBox("Show touch areas on the device", service.touchesShown.value)
    private val areas = DefaultListModel<TouchArea>()
    private val areaList = JBList(areas)

    init {
        Disposer.register(parent, this)
        val group = ButtonGroup()
        val speedRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            add(JBLabel("Speed:"))
            for ((speed, button) in speedButtons) {
                group.add(button)
                button.addActionListener { act { service.setSpeed(speed) } }
                add(button)
            }
        }
        pause.addActionListener { act { service.setPaused(!service.clock.value.paused) } }
        step.addActionListener { act { service.step(1) } }
        step10.addActionListener { act { service.step(10) } }
        reset.addActionListener { act { service.reset() } }
        slowNative.addActionListener { service.slowNative = slowNative.isSelected }
        touches.addActionListener { service.showTouchAreas(touches.isSelected) }
        val controls = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8)
            fun row(vararg c: java.awt.Component) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply { c.forEach { add(it) }; alignmentX = 0f }
            add(row(JBLabel("<html><b>Reanimated</b>: every worklet animation, layout animation and keyframe runs on this clock.</html>")))
            add(speedRow.apply { alignmentX = 0f })
            add(row(pause, step, step10, reset))
            add(row(slowNative))
            add(row(status))
            add(row(JBLabel("<html><b>Touch areas</b>: Gesture Handler's gestures and React Native's touchables, grown by hitSlop (dashed). Orange: smaller than the minimum touch size.</html>")))
            add(row(touches))
        }
        areaList.cellRenderer = object : ColoredListCellRenderer<TouchArea>() {
            override fun customizeCellRenderer(list: JList<out TouchArea>, value: TouchArea, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = if (value.gestureHandler) DocksideIcons.TouchAreas else AllIcons.Nodes.Function
                append(value.kind, if (value.enabled) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                if (value.name != value.kind) append("  ${value.name}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append("  ${points(value.width)} × ${points(value.height)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                if (value.grown) append("  touch area ${points(value.hitWidth)} × ${points(value.hitHeight)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                if (!value.enabled) append("  disabled", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
        }
        areaList.emptyText.text = "Turn on the touch areas to list them"
        areaList.addListSelectionListener {
            if (it.valueIsAdjusting) return@addListSelectionListener
            areaList.selectedValue?.let { a -> dev.dockside.components.ComponentTreeService.getInstance(project).showRect(a.hit) }
        }
        areaList.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount != 2) return
                val area = areaList.selectedValue ?: return
                uiScope.launch {
                    val location = service.location(area)
                    if (location == null) status.text = "No source location for ${area.name}."
                    else dev.dockside.inspector.InspectorService.getInstance(project).open(dev.dockside.inspector.InspectedComponent(area.name, false, location))
                }
            }
        })
        setContent(JPanel(BorderLayout()).apply {
            add(controls, BorderLayout.NORTH)
            add(JBScrollPane(areaList), BorderLayout.CENTER)
        })
        uiScope.launch {
            service.clock.collect { c ->
                speedButtons.forEach { (speed, button) -> button.isSelected = speed == c.speed }
                pause.text = if (c.paused) "Resume" else "Pause"
                pause.icon = if (c.paused) AllIcons.Actions.Resume else AllIcons.Actions.Pause
                step.isEnabled = c.error == null
                step10.isEnabled = c.error == null
                status.text = c.error ?: when {
                    c.paused -> "Paused at ${speedLabel(c.speed)}. Next Frame moves the animations on."
                    c.speed != 1.0 -> "Animations run at ${speedLabel(c.speed)}."
                    else -> "Animations run at normal speed."
                }
            }
        }
        uiScope.launch {
            service.areas.collect { list ->
                val selected = areaList.selectedValue?.id
                areas.clear()
                list.forEach(areas::addElement)
                selected?.let { id -> list.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { areaList.selectedIndex = it } }
            }
        }
        uiScope.launch { service.touchesShown.collect { touches.isSelected = it } }
        uiScope.launch {
            DeviceManager.getInstance(project).selected.collect { slowNative.isVisible = it?.platform != DevicePlatform.IOS }
        }
    }

    private fun act(action: suspend () -> Unit) {
        uiScope.launch { action() }
    }

    companion object {
        val SPEEDS = listOf(1.0, 0.5, 0.25, 0.1)

        fun speedLabel(speed: Double): String = when (speed) {
            1.0 -> "1×"
            0.5 -> "½×"
            0.25 -> "¼×"
            0.1 -> "⅒×"
            else -> "${points(speed)}×"
        }
    }

    override fun dispose() {
        uiScope.cancel()
    }
}
