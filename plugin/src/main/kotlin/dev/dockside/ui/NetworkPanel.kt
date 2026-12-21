package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.network.NetworkRequest
import dev.dockside.network.NetworkService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableCellRenderer

/** Request list and details for the app's network traffic. */
class NetworkPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = NetworkService.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val search = SearchTextField(false)

    private val columns = arrayOf<ColumnInfo<NetworkRequest, *>>(
        column("Status", 70) { r -> r.error?.let { "failed" } ?: r.status?.toString() ?: if (r.isWebSocket) "WS" else "pending" },
        column("Method", 60) { it.method },
        column("Name", 300) { it.name },
        column("Type", 80) { it.type.ifEmpty { it.mimeType } },
        column("Size", 70) { if (it.size > 0) formatSize(it.size) else "" },
        column("Time", 70) { r -> r.durationMillis?.let { formatMillis(it) } ?: "" },
        column("Waterfall", 140) { "" },
    )
    private val model = ListTableModel<NetworkRequest>(*columns)
    private val table = JBTable(model).apply {
        setShowGrid(false)
        autoCreateRowSorter = false
        rowHeight = JBUI.scale(24)
        intercellSpacing = java.awt.Dimension(0, 0)
        setDefaultRenderer(Any::class.java, RequestRenderer())
        emptyText.text = "No requests yet. Network activity appears here while the app runs."
    }
    private val headersTree = JsonTree(plainStrings = true, unfoldDepth = 1)
    private val payloadView = BodyView(project, this)
    private val responseView = BodyView(project, this)
    private val timingView = TimingView()
    private val initiatorView = InitiatorView(project)
    private val detailTabs = JBTabbedPane()

    init {
        Disposer.register(parent, this)
        detailTabs.apply {
            addTab("Headers", JBScrollPane(headersTree))
            addTab("Payload", payloadView)
            addTab("Response", responseView)
            addTab("Timing", JBScrollPane(timingView))
            addTab("Initiator", JBScrollPane(initiatorView))
        }
        headersTree.emptyText.text = "Select a request"
        val splitter = com.intellij.ui.OnePixelSplitter(true, "Dockside.Network.split", 0.5f).apply {
            firstComponent = JBScrollPane(table)
            secondComponent = detailTabs
        }
        setContent(splitter)

        val actions = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Clear", null, AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) = service.clear()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
        }
        // On the selected request: the toolbar and the table's context menu.
        val onRequest = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Edit and Resend…", "Send this request again from the app, with a changed method, URL, headers or body", AllIcons.Actions.Rerun) {
                override fun actionPerformed(e: AnActionEvent) {
                    val request = selected() ?: return
                    val dialog = ResendDialog(project, dev.dockside.network.RequestReplay.draft(request))
                    if (!dialog.showAndGet()) return
                    scope.launch {
                        dev.dockside.network.RequestReplay.send(project.dockside, dialog.draft())?.let { why ->
                            com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                                .createNotification("The request was not sent", why, com.intellij.notification.NotificationType.WARNING).notify(project)
                        }
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selected()?.isWebSocket == false
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Copy as cURL", "Copy the request as a cURL command", AllIcons.Actions.Copy) {
                override fun actionPerformed(e: AnActionEvent) {
                    val request = selected() ?: return
                    com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(dev.dockside.network.RequestReplay.curl(request)))
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selected()?.isWebSocket == false
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        actions.addSeparator()
        actions.addAll(onRequest)
        com.intellij.ui.PopupHandler.installPopupMenu(table, onRequest, "DocksideNetworkRequest")
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideNetwork", actions, true)
        toolbar.targetComponent = this
        val lab = dev.dockside.network.NetworkLabService.getInstance(project)
        val profiles = com.intellij.openapi.ui.ComboBox(dev.dockside.network.NetworkLabService.Profile.entries.toTypedArray()).apply {
            toolTipText = "Network conditions for the app's fetch and XMLHttpRequest requests"
            addActionListener { lab.setProfile(selectedItem as dev.dockside.network.NetworkLabService.Profile) }
        }
        val loss = com.intellij.openapi.ui.ComboBox(arrayOf(0, 5, 10, 25, 50)).apply {
            toolTipText = "Share of requests dropped (packet loss)"
            renderer = javax.swing.DefaultListCellRenderer().let { base ->
                javax.swing.ListCellRenderer<Int> { list, value, index, selected, focus -> base.getListCellRendererComponent(list, "$value% loss", index, selected, focus) }
            }
            addActionListener { lab.setLoss(selectedItem as Int) }
        }
        val rules = javax.swing.JButton("Mocks & Breakpoints…").apply {
            addActionListener { NetworkRulesDialog(project).show() }
        }
        val paused = JPanel(BorderLayout()).apply { isVisible = false; border = JBUI.Borders.empty(2, 8) }
        setToolbar(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(search.apply { border = JBUI.Borders.empty(2, 4) }, BorderLayout.CENTER)
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0)).apply {
                add(profiles)
                add(loss)
                add(rules)
            }, BorderLayout.EAST)
            add(paused, BorderLayout.SOUTH)
        })
        scope.launch {
            lab.paused.collect { held ->
                paused.removeAll()
                paused.isVisible = held.isNotEmpty()
                held.firstOrNull()?.let { p ->
                    paused.add(com.intellij.ui.components.JBLabel("Held at a breakpoint: ${p.method} ${p.url}" + if (held.size > 1) " (+${held.size - 1} more)" else ""), BorderLayout.CENTER)
                    paused.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0)).apply {
                        add(javax.swing.JButton("Continue").apply { addActionListener { lab.release(p, true) } })
                        add(javax.swing.JButton("Fail").apply { addActionListener { lab.release(p, false) } })
                    }, BorderLayout.EAST)
                }
                paused.revalidate()
                paused.repaint()
            }
        }

        search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = reload()
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        reload()
        scope.launch {
            service.changes.collect { changed ->
                if (changed == null) {
                    reload()
                } else {
                    val index = model.items.indexOfFirst { it === changed }
                    when {
                        index >= 0 -> model.fireTableRowsUpdated(index, index)
                        matches(changed) -> model.addRow(changed)
                    }
                    if (selected() === changed) showSelected()
                }
            }
        }
    }

    private fun matches(request: NetworkRequest): Boolean {
        val text = search.text.trim()
        return text.isEmpty() || request.url.contains(text, ignoreCase = true) || request.method.equals(text, ignoreCase = true) ||
            request.name.contains(text, ignoreCase = true) || request.graphql.any { it.label.contains(text, ignoreCase = true) }
    }

    private fun reload() {
        model.items = service.all().filter(::matches)
    }

    private fun selected(): NetworkRequest? = table.selectedRow.takeIf { it >= 0 }?.let { model.getItem(table.convertRowIndexToModel(it)) }

    private fun showSelected() {
        val r = selected() ?: run {
            headersTree.show(null, keepFolds = false)
            payloadView.showMessage("Select a request")
            responseView.showMessage("Select a request")
            timingView.request = null
            initiatorView.show(null)
            return
        }
        headersTree.show(headersOf(r))
        initiatorView.show(r)
        val contentType = r.requestHeaders.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value.orEmpty()
        payloadView.setTitle("Payload", listOfNotNull(contentType.substringBefore(';').ifEmpty { null }, r.requestBody?.let { formatSize(it.toByteArray().size.toLong()) }).joinToString(" · "))
        responseView.setTitle("Response", listOfNotNull(r.mimeType.ifEmpty { null }, r.size.takeIf { it > 0 }?.let { formatSize(it) }).joinToString(" · "))
        r.requestBody?.takeIf { it.isNotEmpty() }?.let { payloadView.showBody(it, contentType) } ?: payloadView.showMessage("This request has no body")
        timingView.request = r
        if (r.isWebSocket) {
            val frames = synchronized(r.frames) { r.frames.joinToString("\n") { (if (it.sent) "↑ " else "↓ ") + it.data } }
            val note = if (r.bodyDropped) "(Older messages were let go to save memory.)\n" else ""
            if (frames.isEmpty()) responseView.showMessage(if (r.bodyDropped) "Older messages were let go to save memory" else "No messages yet") else responseView.showBody(note + frames)
            return
        }
        responseView.showMessage(if (r.finished) "Loading…" else "Waiting for the response…")
        scope.launch {
            val body = service.loadBody(r)
            if (selected() !== r) return@launch
            when {
                body == null && r.bodyDropped -> responseView.showMessage("The body was let go to save memory (Dockside keeps the most recent ones)")
                body == null -> responseView.showMessage(if (r.error != null) "The request failed: ${r.error}" else if (r.finished) "The body is not available" else "Waiting for the response…")
                r.responseBodyBase64 -> responseView.showMessage("Binary data, ${formatSize(body.length * 3L / 4)}")
                body.isEmpty() -> responseView.showMessage("The response has no body")
                else -> responseView.showBody(body, r.mimeType)
            }
        }
    }

    /** General, query parameters, response and request headers: sections that fold, as in Chrome. */
    private fun headersOf(r: NetworkRequest): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
        fun obj(entries: Iterable<Pair<String, String>>) = kotlinx.serialization.json.buildJsonObject { entries.forEach { (k, v) -> put(k, kotlinx.serialization.json.JsonPrimitive(v)) } }
        put("General", obj(buildList {
            add("Request URL" to r.url)
            add("Request Method" to r.method)
            r.status?.let { add("Status Code" to "$it ${r.statusText}".trim()) }
            r.error?.let { add("Error" to it) }
            r.durationMillis?.let { add("Duration" to formatMillis(it)) }
            if (r.size > 0) add("Size" to formatSize(r.size))
        }))
        if (r.graphql.isNotEmpty()) put("GraphQL", obj(buildList {
            r.graphql.forEachIndexed { i, op ->
                val n = if (r.graphql.size > 1) " ${i + 1}" else ""
                add("Operation$n" to op.label)
                op.variables?.let { add("Variables$n" to it) }
            }
            r.graphqlErrors?.let { add("Errors" to it) }
        }))
        val query = r.url.substringAfter('?', "").substringBefore('#')
        if (query.isNotEmpty()) put("Query String Parameters", obj(query.split('&').filter { it.isNotEmpty() }.map { BodyView.decode(it.substringBefore('=')) to BodyView.decode(it.substringAfter('=', "")) }))
        if (r.responseHeaders.isNotEmpty()) put("Response Headers (${r.responseHeaders.size})", obj(r.responseHeaders.entries.sortedBy { it.key.lowercase() }.map { it.key to it.value }))
        if (r.requestHeaders.isNotEmpty()) put("Request Headers (${r.requestHeaders.size})", obj(r.requestHeaders.entries.sortedBy { it.key.lowercase() }.map { it.key to it.value }))
    }

    /** Status in colour, the name with its host and path greyed, and the request on the timeline. */
    private inner class RequestRenderer : com.intellij.ui.ColoredTableCellRenderer() {
        private var waterfall: NetworkRequest? = null
        private var range: Pair<Double, Double>? = null

        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            waterfall = null
            border = JBUI.Borders.empty(0, 6)
            val r = model.getItem(table.convertRowIndexToModel(row))
            val failed = r.failed
            val dim = !r.finished && r.status == null
            val text = value?.toString().orEmpty()
            when (columns[table.convertColumnIndexToModel(column)].name) {
                "Status" -> {
                    val color = when {
                        failed -> JBColor.namedColor("Label.errorForeground", JBColor.RED)
                        (r.status ?: 0) in 300..399 -> JBColor(0xB07D00, 0xD9A343)
                        (r.status ?: 0) in 200..299 -> JBColor(0x2E7D32, 0x6AAB73)
                        else -> null
                    }
                    if (color != null) append("● ", com.intellij.ui.SimpleTextAttributes(com.intellij.ui.SimpleTextAttributes.STYLE_PLAIN, color))
                    append(text, if (dim) com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
                "Method" -> append(text, com.intellij.ui.SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                "Name" -> {
                    append(text, if (failed) com.intellij.ui.SimpleTextAttributes.ERROR_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    val where = runCatching { java.net.URI(r.url).let { u -> (u.host.orEmpty()) + (u.rawPath.orEmpty().substringBeforeLast('/', "")) } }.getOrDefault("")
                    if (where.isNotEmpty()) append("   $where", com.intellij.ui.SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    toolTipText = r.url
                }
                "Waterfall" -> {
                    waterfall = r
                    range = model.items.let { items ->
                        val start = items.minOfOrNull { it.startTime } ?: 0.0
                        val end = items.maxOfOrNull { it.endTime ?: it.responseTime ?: it.startTime } ?: start
                        start to maxOf(end, start + 0.001)
                    }
                }
                else -> append(text, if (dim) com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
            }
        }

        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            val r = waterfall ?: return
            val (start, end) = range ?: return
            val w = width - JBUI.scale(12)
            fun x(t: Double) = JBUI.scale(6) + ((t - start) / (end - start) * w).toInt()
            val y = height / 2 - JBUI.scale(3)
            val h = JBUI.scale(6)
            val g2 = g as java.awt.Graphics2D
            val waitEnd = r.responseTime ?: r.endTime ?: end
            g2.color = JBColor(0xB0BEC5, 0x5A6066)
            g2.fillRect(x(r.startTime), y, maxOf(2, x(waitEnd) - x(r.startTime)), h)
            r.endTime?.let { e ->
                g2.color = if (r.error != null) JBColor.namedColor("Label.errorForeground", JBColor.RED) else JBColor(0x4A90D9, 0x5C9CE6)
                g2.fillRect(x(waitEnd), y, maxOf(2, x(e) - x(waitEnd)), h)
            }
        }
    }

    /** The JavaScript stack that made the request; a project frame opens its source on double-click or Enter. */
    private class InitiatorView(private val project: Project) : com.intellij.ui.components.JBList<dev.dockside.cdp.StackFrame>() {
        private val frames = javax.swing.DefaultListModel<dev.dockside.cdp.StackFrame>()

        init {
            model = frames
            emptyText.text = "Select a request"
            cellRenderer = object : com.intellij.ui.ColoredListCellRenderer<dev.dockside.cdp.StackFrame>() {
                override fun customizeCellRenderer(list: javax.swing.JList<out dev.dockside.cdp.StackFrame>, f: dev.dockside.cdp.StackFrame, index: Int, selected: Boolean, hasFocus: Boolean) {
                    val ours = f.isProjectSource
                    append(f.functionName.ifEmpty { "<anonymous>" } + "  ", if (ours) com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    val place = "${project.basePath?.let { f.file.removePrefix("$it/") } ?: f.file}:${f.line}"
                    append(place, if (ours) com.intellij.ui.SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
            object : com.intellij.ui.DoubleClickListener() {
                override fun onDoubleClick(event: java.awt.event.MouseEvent): Boolean = open()
            }.installOn(this)
            addKeyListener(object : java.awt.event.KeyAdapter() {
                override fun keyPressed(e: java.awt.event.KeyEvent) { if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && open()) e.consume() }
            })
        }

        fun show(r: NetworkRequest?) {
            // First: two requests without a stack have the same (empty) list, and different reasons for it.
            val why = when {
                r == null -> "Select a request"
                r.isWebSocket -> "WebSocket connections show no initiator"
                else -> "No call stack for this request"
            }
            if (emptyText.text != why) emptyText.text = why
            val stack = r?.initiator.orEmpty()
            if (stack == (0 until frames.size()).map { frames[it] }) return
            frames.clear()
            stack.forEach { frames.addElement(it) }
            stack.indexOfFirst { it.isProjectSource }.takeIf { it >= 0 }?.let { selectedIndex = it }
        }

        private fun open(): Boolean {
            val f = selectedValue?.takeIf { it.isProjectSource } ?: return false
            val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(f.file) ?: return false
            com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, (f.line - 1).coerceAtLeast(0), f.column).navigate(true)
            return true
        }
    }

    /** Waiting for the server (time to first byte) and downloading, as bars. */
    private class TimingView : JPanel() {
        var request: NetworkRequest? = null
            set(value) {
                field = value
                revalidate()
                repaint()
            }

        init {
            border = JBUI.Borders.empty(12)
            background = com.intellij.util.ui.UIUtil.getListBackground()
        }

        private fun rows(): List<Triple<String, Long?, java.awt.Color>> {
            val r = request ?: return emptyList()
            val waiting = r.responseTime?.let { ((it - r.startTime) * 1000).toLong() }
            val download = if (r.responseTime != null && r.endTime != null) ((r.endTime!! - r.responseTime!!) * 1000).toLong() else null
            return listOf(
                Triple("Waiting for the server (TTFB)", waiting, JBColor(0xB0BEC5, 0x5A6066)),
                Triple("Content download", download, JBColor(0x4A90D9, 0x5C9CE6)),
            )
        }

        override fun getPreferredSize() = java.awt.Dimension(JBUI.scale(400), JBUI.scale(150))

        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            val r = request ?: return
            val g2 = g as java.awt.Graphics2D
            com.intellij.util.ui.GraphicsUtil.setupAntialiasing(g2)
            g2.font = JBUI.Fonts.label()
            val fm = g2.fontMetrics
            val total = r.durationMillis
            val left = JBUI.scale(12)
            val labelWidth = JBUI.scale(200)
            val barWidth = (width - left * 2 - labelWidth - JBUI.scale(70)).coerceAtLeast(JBUI.scale(40))
            var y = JBUI.scale(16)
            g2.color = com.intellij.util.ui.UIUtil.getContextHelpForeground()
            g2.drawString("Started at ${java.text.SimpleDateFormat("HH:mm:ss.SSS").format(java.util.Date(r.wallTimeMillis))}", left, y + fm.ascent)
            y += fm.height + JBUI.scale(12)
            var offset = 0L
            for ((label, ms, color) in rows()) {
                g2.color = com.intellij.util.ui.UIUtil.getLabelForeground()
                g2.drawString(label, left, y + fm.ascent)
                if (ms != null && total != null && total > 0) {
                    g2.color = color
                    val x0 = left + labelWidth + (offset * barWidth / total).toInt()
                    g2.fillRoundRect(x0, y + JBUI.scale(3), maxOf(JBUI.scale(3), (ms * barWidth / total).toInt()), fm.height - JBUI.scale(6), JBUI.scale(4), JBUI.scale(4))
                    offset += ms
                }
                g2.color = com.intellij.util.ui.UIUtil.getContextHelpForeground()
                g2.drawString(ms?.let { formatMillis(it) } ?: "–", left + labelWidth + barWidth + JBUI.scale(10), y + fm.ascent)
                y += fm.height + JBUI.scale(10)
            }
            g2.color = com.intellij.util.ui.UIUtil.getLabelForeground()
            g2.font = JBUI.Fonts.label().asBold()
            g2.drawString("Total", left, y + fm.ascent)
            g2.drawString(total?.let { formatMillis(it) } ?: if (r.error != null) "failed" else "pending", left + labelWidth + barWidth + JBUI.scale(10), y + fm.ascent)
        }
    }

    private fun column(name: String, width: Int, value: (NetworkRequest) -> String) = object : ColumnInfo<NetworkRequest, String>(name) {
        override fun valueOf(item: NetworkRequest) = value(item)
        override fun getPreferredStringValue() = "X".repeat(width / 8)
    }

    /** For tests: the Initiator tab's rows as shown, and the one selected. */
    internal fun initiatorForTest(): Pair<List<String>, Int> =
        (0 until initiatorView.model.size).map { initiatorView.model.getElementAt(it).let { f -> "${f.functionName} ${f.file}:${f.line}" } } to initiatorView.selectedIndex

    /** For tests: what the Initiator tab says when it lists nothing. */
    internal fun initiatorEmptyForTest(): String = initiatorView.emptyText.text

    /** For tests: selects the last request whose URL contains [url] and shows the tab [tab]. */
    /** For tests: the rows as the Status and Name columns show them, after [search]. */
    internal fun rowsForTest(search: String = ""): List<String> {
        this.search.text = search
        return model.items.map { "${it.status ?: "-"} ${it.name}${if (it.failed) " (failed)" else ""}" }
    }

    /** For tests: selects the last request whose URL contains [url] and shows the tab [tab]. */
    internal fun showForTest(url: String, tab: Int) {
        val index = model.items.indexOfLast { url in it.url }
        if (index >= 0) table.selectionModel.setSelectionInterval(index, index)
        detailTabs.selectedIndex = tab
    }

    private fun formatSize(bytes: Long) = Companion.formatSize(bytes)

    companion object {
        fun formatMillis(ms: Long) = if (ms < 1000) "$ms ms" else "%.2f s".format(ms / 1000.0)

        fun formatSize(bytes: Long) = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f kB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        }
    }

    override fun dispose() {
        scope.cancel()
    }
}
