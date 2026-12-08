package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.host.getInstance
import dev.dockside.overlay.DesignOverlayService
import dev.dockside.preview.PreviewService
import dev.dockside.router.RouterService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JSlider

/** The Design tab: lay a design over the device to compare the app with it. */
class DesignPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = DesignOverlayService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val thisScreen = JBRadioButton("This screen", true)
    private val everyScreen = JBRadioButton("Every screen")
    private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val opacity = JSlider(5, 100, (service.settings.value.opacity * 100).toInt())
    private val overlay = JBRadioButton("Overlay")
    private val difference = JBRadioButton("Difference (black where they match)")
    private val visible = JBCheckBox("Show the design", service.settings.value.visible)
    private val remove = JButton("Remove", AllIcons.General.Remove)

    init {
        Disposer.register(parent, this)
        ButtonGroup().apply { add(thisScreen); add(everyScreen) }
        ButtonGroup().apply { add(overlay); add(difference) }
        val choose = JButton("Choose Image…", AllIcons.FileTypes.Image)
        val paste = JButton("Paste Image", AllIcons.Actions.MenuPaste).apply { toolTipText = "From the clipboard: in Figma, select the frame and use Copy as PNG (⇧⌘C)" }
        val figma = JButton("Figma Frame…").apply { toolTipText = "Render a frame from its Figma link (needs a Figma personal access token)" }
        choose.addActionListener { chooseImage() }
        paste.addActionListener { pasteImage() }
        figma.addActionListener { importFigma() }
        remove.addActionListener { service.designFor(everyScreen.isSelected)?.let(service::remove) }
        opacity.addChangeListener { if (!opacity.valueIsAdjusting) service.setOpacity(opacity.value / 100f) }
        overlay.addActionListener { service.setMode(DesignOverlayService.Mode.OVERLAY) }
        difference.addActionListener { service.setMode(DesignOverlayService.Mode.DIFFERENCE) }
        visible.addActionListener { service.setVisible(visible.isSelected) }
        thisScreen.addActionListener { describe() }
        everyScreen.addActionListener { describe() }
        setContent(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8)
            fun row(vararg c: java.awt.Component) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply { c.forEach { add(it) }; alignmentX = 0f }
            add(row(JBLabel("<html>Lay a design over the device: scaled to the screen's width, from the top.</html>")))
            add(row(JBLabel("For:"), thisScreen, everyScreen))
            add(row(choose, paste, figma, remove))
            add(row(visible))
            add(row(overlay, difference))
            add(row(JBLabel("Opacity:"), opacity))
            add(row(status))
        })
        uiScope.launch {
            combine(service.settings, service.shown, RouterService.getInstance(project).current, PreviewService.getInstance(project).open) { s, _, _, _ -> s }.collect { s ->
                visible.isSelected = s.visible
                overlay.isSelected = s.mode == DesignOverlayService.Mode.OVERLAY.name
                difference.isSelected = s.mode == DesignOverlayService.Mode.DIFFERENCE.name
                opacity.isEnabled = s.mode == DesignOverlayService.Mode.OVERLAY.name
                if (!opacity.valueIsAdjusting) opacity.value = (s.opacity * 100).toInt()
                describe()
            }
        }
    }

    private fun describe() {
        val s = service.settings.value
        val key = service.designFor(everyScreen.isSelected)
        remove.isEnabled = key != null && key in s.designs
        val screen = service.screenKey()
        val shown = service.shown.value
        status.text = when {
            key == null -> "Run the app to choose its screen."
            shown == null && s.designs.isEmpty() -> "No design yet."
            shown == null -> "No design for ${screen ?: "this screen"}."
            shown.key == DesignOverlayService.EVERY_SCREEN -> "Showing the design for every screen."
            else -> "Showing the design for ${shown.key.removePrefix("preview:")}."
        }
    }

    private fun target(): String? {
        val key = service.designFor(everyScreen.isSelected)
        if (key == null) status.text = "Run the app first: the design belongs to the screen it shows."
        return key
    }

    private fun chooseImage() {
        val key = target() ?: return
        val file = FileChooser.chooseFile(com.intellij.openapi.fileChooser.FileChooserDescriptor(true, false, false, false, false, false).withExtensionFilter("Images", "png", "jpg", "jpeg", "webp", "gif", "bmp"), project, null) ?: return
        val image = runCatching { ImageIO.read(file.inputStream) }.getOrNull()
        if (image == null) {
            status.text = "${file.name} could not be read as an image."
            return
        }
        service.setDesign(key, image)
    }

    private fun pasteImage() {
        val key = target() ?: return
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val image = runCatching { clipboard.getData(DataFlavor.imageFlavor) as? java.awt.Image }.getOrNull()
        if (image == null) {
            status.text = "The clipboard holds no image. In Figma: select the frame, then Copy as PNG (⇧⌘C)."
            return
        }
        val buffered = image as? BufferedImage ?: BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB).also {
            it.createGraphics().apply { drawImage(image, 0, 0, null); dispose() }
        }
        service.setDesign(key, buffered)
    }

    private fun importFigma() {
        val key = target() ?: return
        val link = Messages.showInputDialog(project, "Link to the frame (in Figma: right-click the frame › Copy/Paste as › Copy link to selection):", "Figma Frame", null) ?: return
        if (DesignOverlayService.parseFigmaLink(link) == null) {
            status.text = "Not a link to a Figma frame: it needs a node-id."
            return
        }
        var token = service.figmaToken
        if (token.isNullOrBlank()) {
            token = Messages.showPasswordDialog(project, "Figma personal access token (Figma › Settings › Security), kept in the IDE's password storage:", "Figma Token", null) ?: return
            service.figmaToken = token
        }
        status.text = "Asking Figma for the frame…"
        uiScope.launch {
            runCatching { service.importFigma(link, token) }
                .onSuccess {
                    service.setDesign(key, it)
                    status.text = "Imported the frame from Figma (${it.width}×${it.height})."
                }
                .onFailure {
                    if (it.message?.contains("403") == true) service.figmaToken = null
                    status.text = it.message ?: "Figma could not render the frame."
                }
        }
    }

    override fun dispose() {
        uiScope.cancel()
    }
}
