package dev.dockside.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.dockside.network.RequestReplay
import java.awt.Dimension
import javax.swing.JComponent

/** Edits a captured request before the app sends it again: method, URL, headers and body. */
class ResendDialog(project: Project, private val original: RequestReplay.Draft) : DialogWrapper(project) {
    private val method = ComboBox(arrayOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")).apply {
        isEditable = true
        selectedItem = original.method
    }
    private val url = JBTextField(original.url)
    private val headers = area(original.headerText)
    private val body = area(original.body.orEmpty())

    init {
        title = "Edit and Resend"
        setOKButtonText("Send")
        init()
    }

    private fun area(text: String) = JBTextArea(text).apply {
        font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
        lineWrap = false
    }

    fun draft() = RequestReplay.Draft((method.editor.item as? String ?: original.method).trim().uppercase(), url.text.trim(), RequestReplay.parseHeaders(headers.text), body.text.ifEmpty { null })

    override fun getPreferredFocusedComponent(): JComponent = url

    override fun doValidate(): ValidationInfo? =
        if (!url.text.trim().startsWith("http://") && !url.text.trim().startsWith("https://")) ValidationInfo("The URL must start with http:// or https://", url) else null

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Method:", method)
        .addLabeledComponent("URL:", url)
        .addLabeledComponent("Headers (Name: value, one per line):", JBScrollPane(headers).apply { preferredSize = Dimension(JBUI.scale(620), JBUI.scale(150)) }, true)
        .addLabeledComponent("Body:", JBScrollPane(body).apply { preferredSize = Dimension(JBUI.scale(620), JBUI.scale(180)) }, true)
        .addComponent(com.intellij.ui.components.JBLabel("The app sends it with its own networking, so it appears in the list like any other request.").apply {
            foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
        })
        .panel
}
