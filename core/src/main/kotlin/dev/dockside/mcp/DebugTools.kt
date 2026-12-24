package dev.dockside.mcp

import dev.dockside.cdp.StackFrame
import dev.dockside.components.ComponentDetails
import dev.dockside.components.ComponentNode
import dev.dockside.components.ComponentTreeService
import dev.dockside.components.EditTarget
import dev.dockside.components.ValueItem
import dev.dockside.core.host.Dockside
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.ToolError
import dev.dockside.crash.CrashService
import dev.dockside.device.PhoneEvent
import dev.dockside.inspector.InspectorService
import dev.dockside.logs.NativeLogService
import dev.dockside.mcp.DocksideTools.bool
import dev.dockside.mcp.DocksideTools.int
import dev.dockside.mcp.DocksideTools.num
import dev.dockside.mcp.DocksideTools.requireApp
import dev.dockside.mcp.DocksideTools.requireSession
import dev.dockside.mcp.DocksideTools.str
import dev.dockside.mcp.DocksideTools.tool
import dev.dockside.network.NetworkLabService
import dev.dockside.perf.PerformanceService
import dev.dockside.perf.StartupService
import dev.dockside.preview.PreviewResult
import dev.dockside.preview.PreviewService
import dev.dockside.preview.RegisteredPreview
import dev.dockside.recording.RecordingService
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.secrets.Secrets
import dev.dockside.settings.AppPermission
import dev.dockside.settings.DeviceSettingsService
import dev.dockside.settings.PermissionAction
import dev.dockside.settings.PushService
import dev.dockside.settings.TextSize
import dev.dockside.state.StateService
import dev.dockside.storage.AppFiles
import dev.dockside.storage.StorageService
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The tools that reach Dockside's other tabs: previews, components, state, storage, crashes, native
 * logs, network conditions and mocks, push, recording, device settings and performance.
 */
internal object DebugTools {
    private fun json(text: String, what: String): JsonElement =
        runCatching { Json.parseToJsonElement(text) }.getOrElse { throw ToolError("$what is not valid JSON: ${it.message}") }

    private fun where(frame: StackFrame?) = frame?.let { "${it.file}:${it.line}" }.orEmpty()

    private fun ms(value: Double) = "%.1f ms".format(Locale.ROOT, value)

    private suspend fun previews(ctx: DocksideContext): List<RegisteredPreview> {
        requireApp(ctx)
        return PreviewService.getInstance(ctx).list()
    }

    /** By its number in rn_previews, its title (when only one has it), or the app's own id. */
    private fun findPreview(previews: List<RegisteredPreview>, id: String): RegisteredPreview =
        id.trim().removePrefix("#").toIntOrNull()?.let { previews.getOrNull(it - 1) }
            ?: previews.firstOrNull { it.id == id }
            ?: previews.filter { it.title.equals(id.trim(), ignoreCase = true) }.let { same ->
                if (same.size > 1) throw ToolError("Several previews are called $id: use their number (${same.joinToString { "${previews.indexOf(it) + 1}" }}).")
                same.singleOrNull()
            }
            ?: throw ToolError("Unknown preview $id. Previews: ${previews.mapIndexed { i, p -> "${i + 1} ${p.title}" }.joinToString().ifEmpty { "none" }}")

    private suspend fun describeProps(ctx: DocksideContext, preview: RegisteredPreview): String =
        PreviewService.getInstance(ctx).props(preview).joinToString("\n") { p ->
            val choices = if (p.choices.isEmpty()) "" else " one of ${p.choices.joinToString("|")}"
            "  ${p.name}\t${p.type}$choices\t${p.value}${if (p.set) "" else " (not set)"}${if (p.editable) "" else " (read only)"}"
        }.ifEmpty { "  (no props)" }

    private fun treeText(nodes: List<ComponentNode>, depth: Int, maxDepth: Int, out: StringBuilder, budget: IntArray) {
        for (n in nodes) {
            if (budget[0]-- <= 0) return
            out.append("  ".repeat(depth)).append(n.name)
            n.key?.takeIf { it != "null" }?.let { out.append(" key=").append(it) }
            out.append(" #").append(n.id).append('\n')
            if (depth + 1 < maxDepth) treeText(n.children, depth + 1, maxDepth, out, budget)
            else if (n.children.isNotEmpty()) out.append("  ".repeat(depth + 1)).append("… ${n.children.size} more\n")
        }
    }

    private fun values(items: List<ValueItem>, indent: String, out: StringBuilder, depth: Int = 0) {
        for (v in items) {
            out.append(indent).append(v.name).append(": ").append(v.preview)
            if (v.editable) out.append("  [path ${JsonArray(v.path)}]")
            out.append('\n')
            if (depth < 2) v.children?.let { values(it, "$indent  ", out, depth + 1) }
        }
    }

    private fun detailsText(d: ComponentDetails) = buildString {
        append("${d.name} #${d.id}${d.key?.takeIf { it != "null" }?.let { " key=$it" }.orEmpty()}\n")
        d.location?.let { append("Defined at ${where(it)}\n") }
        d.usage?.let { append("Used at ${where(it)}\n") }
        if (d.owners.isNotEmpty()) append("Owners: ${d.owners.joinToString(" < ") { "${it.name} #${it.id}" }}\n")
        append("Props:\n"); values(d.props, "  ", this)
        if (d.hooks.isNotEmpty()) {
            append("Hooks:\n")
            d.hooks.forEach { h -> append("  [${h.index}] ${h.kind}\n"); values(listOf(h.value), "    ", this) }
        }
        d.state?.let { append("State:\n"); values(it, "  ", this) }
    }

    private suspend fun stores(ctx: DocksideContext, name: String): List<StateService.Source> {
        requireApp(ctx)
        val all = StateService.getInstance(ctx).list() ?: throw ToolError("The app did not answer.")
        if (all.isEmpty()) throw ToolError("No Redux, Zustand, Jotai or React Query store found in the app.")
        return all.filter { name.isBlank() || it.id == name || name.lowercase() in it.name.lowercase() }
            .ifEmpty { throw ToolError("No store matches $name: ${all.joinToString { it.name }}") }
    }

    val all = listOf(
        tool("rn_previews", "Lists the component previews registered in the running app with preview() from dockside-preview: number, title and file:line. Show one with rn_preview_show.") { ctx, _ ->
            previews(ctx).mapIndexed { i, p -> "${i + 1}\t${p.title}\t${where(p.location)}" }.joinToString("\n")
                .ifEmpty { "No previews. A component gets one with preview(<Component />) from the dockside-preview package." }
        },

        tool("rn_preview_show", "Shows one preview alone on the device and returns its props (each with its type and value). props sets some of them (a JSON object; null removes one); width gives the frame a width in points (0: the screen's).",
            str("id", "Preview number or title from rn_previews"),
            str("props", "JSON object of props to set, e.g. {\"disabled\": true}", ""),
            int("width", "Frame width in points; 0 for the screen width", 0)) { ctx, args ->
            val service = PreviewService.getInstance(ctx)
            val preview = findPreview(previews(ctx), args.string("id"))
            when (val result = service.show(preview)) {
                is PreviewResult.Failed -> throw ToolError(result.message)
                PreviewResult.Shown -> Unit
            }
            args.int("width").takeIf { it > 0 }?.let { service.setFrame(it) }
            val props = args.string("props")
            if (props.isNotBlank()) {
                val values = json(props, "props") as? JsonObject ?: throw ToolError("props must be a JSON object.")
                if (!service.setProps(preview, values)) throw ToolError("The app did not apply the props.")
            }
            "Showing ${preview.title} (${where(preview.location)}).\nProps:\n${describeProps(ctx, preview)}\nTake rn_screenshot to see it; rn_preview_close goes back to the app."
        },

        tool("rn_preview_close", "Leaves the preview and goes back to the app.") { ctx, _ ->
            PreviewService.getInstance(ctx).close()
            "Back to the app."
        },

        tool("rn_component_tree", "The app's React component tree: one component per line, indented, with its id (#n) for rn_component_details. host includes native views (View, Text). find lists only the components whose name contains it, each with its owners.",
            bool("host", "Include host components", false),
            int("depth", "Maximum depth", 40),
            int("limit", "Maximum number of lines", 400),
            str("find", "Only components whose name contains this text", "")) { ctx, args ->
            requireApp(ctx)
            val raw = RuntimeBridge.getInstance(ctx).call("componentTree", buildJsonObject { put("host", args.boolean("host")) }) as? JsonObject
                ?: throw ToolError("The app did not return its component tree.")
            val tree = ComponentTreeService.parseTree(raw)
            val find = args.string("find").trim()
            if (find.isNotEmpty()) {
                val found = StringBuilder()
                var count = 0
                fun search(nodes: List<ComponentNode>, path: List<ComponentNode>) {
                    for (n in nodes) {
                        if (count >= args.int("limit")) return
                        if (n.name.contains(find, ignoreCase = true)) {
                            count++
                            found.append("${n.name} #${n.id}")
                            val owners = path.asReversed().filter { !it.host }.take(4)
                            if (owners.isNotEmpty()) found.append("  in ").append(owners.joinToString(" < ") { "${it.name} #${it.id}" })
                            found.append('\n')
                        }
                        search(n.children, path + n)
                    }
                }
                search(tree.roots, emptyList())
                return@tool found.toString().trimEnd().ifEmpty { "No component's name contains $find." }
            }
            val out = StringBuilder()
            val budget = intArrayOf(args.int("limit").coerceIn(10, 5000))
            treeText(tree.roots, 0, args.int("depth").coerceIn(1, 200), out, budget)
            if (budget[0] < 0 || tree.truncated) out.append("(truncated)\n")
            out.toString().trimEnd().ifEmpty { "No components." }
        },

        tool("rn_component_details", "A component's props, hooks (with their state) and class state, its owners, and where it is defined and used. Editable values show their path for rn_component_edit.",
            int("id", "Component id from rn_component_tree")) { ctx, args ->
            requireApp(ctx)
            val service = ComponentTreeService.getInstance(ctx)
            val details = service.details(args.int("id")) ?: throw ToolError("No component #${args.int("id")}: it may have unmounted; list the tree again.")
            service.highlight(details.id)
            detailsText(details)
        },

        tool("rn_component_edit", "Changes a value of a mounted component live: a prop, a hook's state (useState / useReducer) or a class component's state.",
            int("id", "Component id"),
            str("target", "prop, hook:<index> or state"),
            str("path", "JSON array path of the value, as rn_component_details shows it"),
            str("value", "The new value as JSON")) { ctx, args ->
            requireApp(ctx)
            val targetText = args.string("target").lowercase()
            val target = when {
                targetText == "prop" -> EditTarget.Prop
                targetText == "state" -> EditTarget.ClassState
                targetText.startsWith("hook:") -> EditTarget.Hook(targetText.removePrefix("hook:").toIntOrNull() ?: throw ToolError("Use hook:<index>."))
                else -> throw ToolError("Use target prop, hook:<index> or state.")
            }
            val path = json(args.string("path"), "path") as? JsonArray ?: throw ToolError("path must be a JSON array.")
            val applied = ComponentTreeService.getInstance(ctx).edit(args.int("id"), target, path, json(args.string("value"), "value"))
            if (applied) "Changed." else throw ToolError("The app did not apply the change.")
        },

        tool("rn_state", "The app's Redux, Zustand, Jotai and React Query stores: current state (JSON) and the latest actions with what each changed. store narrows to one.",
            str("store", "Store name or id; empty for all", ""),
            int("history", "Latest actions to list per store", 20),
            int("maxChars", "Maximum characters of state per store", 20_000)) { ctx, args ->
            val limit = args.int("maxChars").coerceIn(200, 500_000)
            stores(ctx, args.string("store")).joinToString("\n\n") { s ->
                buildString {
                    append("${s.name} (${s.kind}, id ${s.id})${if (s.canJump) ", time travel with rn_state_jump" else ""}\n")
                    append("State: ").append(Secrets.of(ctx).hideAndCut(s.state, limit)).append(if (s.state.length > limit) "… (truncated)\n" else "\n")
                    s.history.takeLast(args.int("history").coerceIn(0, 500)).forEach { e ->
                        append("  #${e.seq} ${e.label}${e.payload?.let { " payload ${Secrets.of(ctx).hideAndCut(it.toString(), 300)}" }.orEmpty()}\n")
                        e.changes.take(8).forEach { c -> append("      ${c.kind} ${c.pathText}: ${c.before?.toString()?.let { Secrets.of(ctx).hideAndCut(it, 120) } ?: "-"} → ${c.after?.toString()?.let { Secrets.of(ctx).hideAndCut(it, 120) } ?: "-"}\n") }
                        if (e.changeCount > 8) append("      … ${e.changeCount - 8} more changes\n")
                    }
                }.trimEnd()
            }
        },

        tool("rn_state_jump", "Time travel: puts a store back to its state after one action (its #seq from rn_state).",
            str("store", "Store name or id"), int("seq", "Action number from rn_state")) { ctx, args ->
            val source = stores(ctx, args.string("store")).singleOrNull() ?: throw ToolError("Name one store.")
            if (!source.canJump) throw ToolError("${source.name} can't be put back to an earlier state.")
            val entry = source.history.firstOrNull { it.seq == args.int("seq").toLong() } ?: throw ToolError("${source.name} has no action #${args.int("seq")} any more.")
            if (StateService.getInstance(ctx).jump(source, entry)) "${source.name} is back to its state after #${entry.seq} ${entry.label}." else throw ToolError("The app refused.")
        },

        tool("rn_storage", "The app's storage: Async Storage, MMKV and SecureStore entries, and its SQLite databases. With store and key, writes value instead (delete: true removes the key).",
            str("store", "To write: asyncStorage, secureStore or mmkv:<id>", ""),
            str("key", "To write: the key", ""),
            str("value", "To write: the value", ""),
            bool("delete", "Remove the key", false)) { ctx, args ->
            requireApp(ctx)
            val service = StorageService.getInstance(ctx)
            val contents = service.list() ?: throw ToolError("The app did not answer.")
            val storeName = args.string("store")
            if (storeName.isNotBlank()) {
                val (kind, id) = storeName.split(":", limit = 2).let { it[0] to it.getOrNull(1) }
                val store = contents.stores.firstOrNull { it.kind.equals(kind, true) && (id == null || it.id == id) }
                    ?: throw ToolError("No store $storeName: ${contents.stores.joinToString { it.kind + (it.id?.let { i -> ":$i" } ?: "") }}")
                val key = args.string("key").ifBlank { throw ToolError("Give the key.") }
                val value = if (args.boolean("delete")) null else args.string("value")
                return@tool if (service.set(store, key, value)) (if (value == null) "Removed $key." else "Wrote $key.") else throw ToolError("The app did not apply it.")
            }
            buildString {
                contents.stores.forEach { s ->
                    append("${s.label} (store ${s.kind}${s.id?.let { ":$it" }.orEmpty()}), ${s.entries.size} entries\n")
                    s.entries.forEach { e -> append("  ${e.key}\t${e.value?.let { Secrets.of(ctx).hideAndCut(it, 2000) } ?: "(null)"}\n") }
                }
                if (contents.databases.isNotEmpty()) append("SQLite databases (query with rn_sqlite): ${contents.databases.joinToString()}\n")
            }.trimEnd().ifEmpty { "No storage found." }
        },

        tool("rn_app_files", "The files the app keeps on the device (documents, caches, temporary files) on a simulator or, for a debug build, on Android. With the path of a folder lists it; with that of a file returns its text, or copies it to this computer and returns where when it is not text or longer than max_chars. A secret in the text shows as its name (one shorter than 4 characters may still show, and one shorter than 6 inside a longer word or number).",
            str("path", "Relative to the app's data folder, such as Documents or files/log.txt; empty for the top", ""),
            int("max_chars", "The longest text to return, up to 100000", 20_000)) { ctx, args ->
            val files = AppFiles.getInstance(ctx)
            try {
                appFiles(ctx, files, args.string("path"), args.int("max_chars").coerceIn(1, 100_000))
            } catch (e: AppFiles.Unreadable) {
                throw ToolError(e.message.orEmpty())
            }
        },

        tool("rn_sqlite", "Runs SQL on one of the app's SQLite databases (from rn_storage) and returns the rows, tab separated.",
            str("database"), str("sql"), int("limit", "Maximum rows", 200)) { ctx, args ->
            requireApp(ctx)
            val result = runCatching { StorageService.getInstance(ctx).query(args.string("database"), args.string("sql")) }
                .getOrElse { throw ToolError(it.message ?: "The query failed.") }
            buildString {
                if (result.columns.isNotEmpty()) append(result.columns.joinToString("\t")).append('\n')
                result.rows.take(args.int("limit").coerceIn(1, 10_000)).forEach { append(it.joinToString("\t") { v -> v ?: "NULL" }).append('\n') }
                if (result.rows.size > args.int("limit")) append("… ${result.rows.size - args.int("limit")} more rows\n")
                result.changes?.let { append("$it rows changed\n") }
            }.trimEnd().ifEmpty { "No rows." }
        },

        tool("rn_crashes", "The app's native crashes on the selected device (iOS crash reports, Android Java and native crashes), newest first, with the crashing thread; frames in the project show file:line.",
            int("limit", "Maximum number of crashes", 5),
            bool("raw", "Include the full report of the newest one", false)) { ctx, args ->
            val service = CrashService.getInstance(ctx)
            service.refresh()
            val crashes = service.crashes.value.sortedByDescending { it.time }.take(args.int("limit").coerceIn(1, 50))
            if (crashes.isEmpty()) return@tool "No crashes of the app on this device."
            buildString {
                crashes.forEach { c ->
                    append("${c.time} ${c.platform} ${c.title}${c.reason?.let { ": $it" }.orEmpty()}\n")
                    c.frames.take(25).forEach { f -> append("  ${f.text}${f.file?.let { "  ($it:${f.line})" }.orEmpty()}\n") }
                }
                if (args.boolean("raw")) append("\nFull report:\n").append(Secrets.of(ctx).hideAndCut(crashes.first().raw, 100_000))
            }.trimEnd()
        },

        tool("rn_native_logs", "Recent native log lines of the app launched by Dockside (iOS unified log, Android logcat), newest last. filter keeps lines containing it (case-insensitive). " +
            "The last line gives a cursor: pass it as after to get only the lines logged since.",
            str("filter", "Text the lines must contain", ""),
            int("limit", "Maximum number of lines", 200),
            int("after", "Cursor from an earlier call: only lines logged after it; 0 for the latest lines", 0)) { ctx, args ->
            val service = NativeLogService.getInstance(ctx)
            service.note.value?.let { return@tool it }
            val filter = args.string("filter").lowercase()
            val after = args.long("after").coerceAtLeast(0)
            val page = service.linesAfter(after)
            val matching = page.lines.filter { filter.isEmpty() || filter in it.lowercase() }
            val limit = args.int("limit").coerceIn(1, 5000)
            val shown = matching.takeLast(limit)
            val body = shown.joinToString("\n").ifEmpty {
                when {
                    after > 0 && service.process.value != null -> "No new matching lines."
                    service.process.value != null -> "No matching lines."
                    dev.dockside.project.AppRunner.getInstance(ctx).state.value is dev.dockside.project.RunState.Launched -> "The native log is starting: try again in a few seconds."
                    else -> "No native log yet: run the app with rn_run_app."
                }
            }
            buildString {
                if (page.restarted) append("(Cursor $after is from before the log started again: these are all the lines kept since.)\n")
                if (page.missed > 0) {
                    val which = if (after > 0 && !page.restarted) "lines after cursor $after" else "older lines"
                    append("(${page.missed} $which were dropped before this call: only the last ${NativeLogService.MAX_LINES} are kept.)\n")
                }
                if (matching.size > shown.size) append("(${matching.size - shown.size} earlier lines left out: raise limit to see them.)\n")
                append(body)
                if (page.last > 0) append("\n[cursor ${page.last}: pass after=${page.last} for newer lines]")
            }
        },

        tool("rn_network_conditions", "Throttles the app's network or takes it offline (requests from fetch / XMLHttpRequest), and drops a share of requests. Without arguments, tells the current setting.",
            str("profile", "none, fast_4g, g4, g3, slow_3g, edge or offline; empty to keep", ""),
            int("loss", "Share of requests to drop, 0..100; -1 to keep", -1)) { ctx, args ->
            val lab = NetworkLabService.getInstance(ctx)
            val name = args.string("profile")
            if (name.isNotBlank()) {
                lab.setProfile(NetworkLabService.Profile.entries.firstOrNull { it.name.equals(name, true) || it.label.equals(name, true) }
                    ?: throw ToolError("Use one of ${NetworkLabService.Profile.entries.joinToString { it.name.lowercase() }}."))
            }
            args.int("loss").takeIf { it >= 0 }?.let { lab.setLoss(it) }
            "Network: ${lab.profile.value.label}, ${lab.loss.value}% of requests dropped."
        },

        tool("rn_network_mocks", "Mocks, delays, fails or pauses the app's requests whose URL contains a text. rules is a JSON array replacing all rules: [{\"url\": \"/api/user\", \"method\": \"GET\", \"action\": \"mock\" | \"fail\" | \"pause\", \"status\": 200, \"body\": \"{...}\", \"contentType\": \"application/json\", \"delayMs\": 0}]; [] removes them. Without rules, lists the rules, the paused requests and what was handled. Paused requests wait for rn_network_release.",
            str("rules", "JSON array of rules; empty to only list", "")) { ctx, args ->
            val lab = NetworkLabService.getInstance(ctx)
            val text = args.string("rules")
            if (text.isNotBlank()) {
                val array = json(text, "rules") as? JsonArray ?: throw ToolError("rules must be a JSON array.")
                lab.setRules(array.map { element ->
                    val o = element as? JsonObject ?: throw ToolError("Each rule is a JSON object.")
                    fun s(k: String) = (o[k] as? JsonPrimitive)?.content
                    NetworkLabService.Rule(
                        url = s("url") ?: throw ToolError("Each rule needs url."),
                        method = s("method")?.takeIf { it.isNotBlank() },
                        action = s("action")?.let { a -> NetworkLabService.Rule.Action.entries.firstOrNull { it.name.equals(a, true) } ?: throw ToolError("action is mock, fail or pause.") }
                            ?: NetworkLabService.Rule.Action.MOCK,
                        status = s("status")?.toIntOrNull() ?: 200,
                        body = (o["body"] as? JsonPrimitive)?.content ?: o["body"]?.toString().orEmpty(),
                        contentType = s("contentType") ?: "application/json",
                        delayMs = s("delayMs")?.toIntOrNull() ?: 0,
                    )
                })
            }
            buildString {
                append("Rules:\n")
                lab.rules.value.forEach { r -> append("  ${r.action.name.lowercase()} ${r.method ?: "*"} *${r.url}* → ${r.status}${if (r.delayMs > 0) " after ${r.delayMs} ms" else ""}\n") }
                if (lab.rules.value.isEmpty()) append("  (none)\n")
                if (lab.paused.value.isNotEmpty()) {
                    append("Paused requests:\n")
                    lab.paused.value.forEach { append("  ${it.id}\t${it.method} ${it.url}\n") }
                }
                lab.handled.value.takeLast(20).forEach { append("  handled: ${it.method} ${it.url} → ${it.outcome} (${it.millis} ms)\n") }
            }.trimEnd()
        },

        tool("rn_network_resend", "Sends a captured request again from the app (its own networking: same cookies, certificates and mocks), optionally changed, and lists it in rn_network_requests like any other. Values left empty keep the original's.",
            str("id", "Request id from rn_network_requests"),
            str("method", "Another method, e.g. POST", ""),
            str("url", "Another URL", ""),
            str("headers", "JSON object of headers to set or replace; a null value removes one", ""),
            str("body", "Another body", "")) { ctx, args ->
            requireApp(ctx)
            val request = dev.dockside.network.NetworkService.getInstance(ctx).all().firstOrNull { it.id == args.string("id") } ?: throw ToolError("Unknown request ${args.string("id")}")
            if (request.isWebSocket) throw ToolError("A WebSocket can't be sent again.")
            var draft = dev.dockside.network.RequestReplay.draft(request)
            args.string("method").takeIf { it.isNotBlank() }?.let { draft = draft.copy(method = it.uppercase()) }
            args.string("url").takeIf { it.isNotBlank() }?.let { draft = draft.copy(url = it) }
            args.string("body").takeIf { it.isNotEmpty() }?.let { draft = draft.copy(body = it) }
            args.string("headers").takeIf { it.isNotBlank() }?.let { text ->
                val changes = json(text, "headers") as? JsonObject ?: throw ToolError("headers must be a JSON object.")
                val kept = draft.headers.filter { h -> changes.keys.none { it.equals(h.first, ignoreCase = true) } }
                val set = changes.entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.let { k to it.content } }
                draft = draft.copy(headers = kept + set)
            }
            dev.dockside.network.RequestReplay.send(ctx, draft)?.let { throw ToolError(it) }
            "Sent ${draft.method} ${draft.url}. See rn_network_requests for its answer."
        },

        tool("rn_network_release", "Lets a request paused by a pause rule go on (proceed: true) or fail.",
            int("id", "Paused request id from rn_network_mocks"), bool("proceed", "true: send it on; false: fail it", true)) { ctx, args ->
            val lab = NetworkLabService.getInstance(ctx)
            val paused = lab.paused.value.firstOrNull { it.id == args.int("id") } ?: throw ToolError("No paused request ${args.int("id")}.")
            lab.release(paused, args.boolean("proceed"))
            if (args.boolean("proceed")) "Released ${paused.url}." else "Failed ${paused.url}."
        },

        tool("rn_phone", "Has the Android emulator receive a text message (such as a sign-in code) or a phone call, as from the phone network: to test code autofill, or an app that is interrupted. A call rings in a banner that rn_screen does not list, until answer or hang_up.",
            str("action", "text, call, answer (the call that rings) or hang_up"), str("number", "The number it comes from: digits, with + before them if you like", "5551234"), str("text", "With action text: the message. The emulator loses most emoji", "")) { ctx, args ->
            val session = DocksideTools.requireInput(ctx)
            val number = args.string("number").filterNot { it in " ()-" }
            if (!Regex("\\+?[0-9]{3,15}").matches(number)) throw ToolError("number must be 3 to 15 digits, with + before them if you like.")
            val text = args.string("text")
            val event = when (args.string("action").trim().lowercase()) {
                "text" -> PhoneEvent.Text(number, Secrets.of(ctx).fill(text).ifBlank { throw ToolError("Give the message in text.") })
                "call" -> PhoneEvent.Call(number)
                "answer" -> PhoneEvent.Answer(number)
                "hang_up" -> PhoneEvent.HangUp(number)
                else -> throw ToolError("action must be text, call, answer or hang_up.")
            }
            try {
                session.phone(event)
            } catch (e: UnsupportedOperationException) {
                throw ToolError(e.message.orEmpty())
            } catch (e: IllegalArgumentException) {
                throw ToolError(e.message.orEmpty())
            }
            when (event) {
                is PhoneEvent.Text -> "Sent a text from $number." + if (event.text.any(Char::isSurrogate)) " Not as written: the emulator drops or changes characters above U+FFFF, such as most emoji." else ""
                is PhoneEvent.Call -> "$number is calling."
                is PhoneEvent.HangUp -> "No call from $number is open now."
                is PhoneEvent.Answer -> "Answered the call. End it with hang_up and its number."
            }
        },

        tool("rn_send_file", "Adds a file of this computer to a simulator or an Android device, where the app's pickers find it: a photo or video in its photos, contacts (.vcf) on a simulator in Contacts, anything else in Files (Downloads on Android).",
            str("path", "Absolute path, or relative to the project")) { ctx, args ->
            // Also to one that is only shown: no tap is needed.
            val device = requireSession(ctx).device
            val file = java.io.File(args.string("path")).let {
                if (it.isAbsolute) it else java.io.File(ctx.root ?: throw ToolError("No project is open: give an absolute path."), it.path)
            }
            try {
                dev.dockside.device.SendFiles.send(ctx, device, listOf(file))
            } catch (e: dev.dockside.device.SendFiles.NotSent) {
                throw ToolError(e.message.orEmpty())
            }
        },

        tool("rn_send_push", "Sends a push notification to the app on the simulator or emulator. data is the JSON payload's custom data.",
            str("title"), str("body", default = ""), str("data", "JSON object", "{}"),
            bool("allow", "Allow notifications first when the app may not show them (restarts an iOS simulator)", false)) { ctx, args ->
            requireSession(ctx)
            val service = PushService.getInstance(ctx)
            var sent = service.sendNotification(args.string("title"), args.string("body"), args.string("data"))
            if (sent.notAllowed && args.boolean("allow")) {
                DeviceSettingsService.getInstance(ctx).setPermission(AppPermission.NOTIFICATIONS, PermissionAction.GRANT)
                sent = service.sendNotification(args.string("title"), args.string("body"), args.string("data"))
            }
            when {
                sent.ok && sent.notAllowed -> "Sent: ${sent.how} Call again with allow: true to see the banner."
                sent.ok -> "Sent: ${sent.how}"
                else -> throw ToolError("Not sent: ${sent.how}")
            }
        },

        tool("rn_record", "Screen video of the device as MP4: start, stop (returns the file), or replay (saves the last 30 seconds, which are always kept). Shows where the screen is touched.",
            str("action", "start, stop or replay"), bool("shorten", "With start: cut the parts where nothing moves to a second each", false)) { ctx, args ->
            requireSession(ctx)
            val recording = RecordingService.getInstance(ctx)
            when (args.string("action").lowercase()) {
                "start" -> { recording.startRecording(shorten = args.boolean("shorten") || ctx.settings.state.shortenStillParts); "Recording. Call rn_record with stop to save it." }
                "stop" -> if (!recording.recording.value) throw ToolError("Not recording.") else recording.stopRecording().absolutePath
                "replay" -> recording.saveReplay().absolutePath
                else -> throw ToolError("Use start, stop or replay.")
            }
        },

        tool("rn_device_settings", "Changes a device setting. setting and value: text_size (xs, s, m, l, xl, xxl, a11y), contrast (on/off), reduce_motion (on/off), locale (e.g. fr-FR; reset for the default), location (\"lat,lng\"), clean_status_bar (on/off), permission (<name>:grant|revoke|reset, names camera, microphone, photos, location, contacts, calendar, notifications, motion, reminders), biometric (match / fail: scan a finger or face), biometric_enrolled (on/off), clipboard (text to put on the device's clipboard, which may hold {{secret:NAME}} as in rn_type_text), open_url (a URL).",
            str("setting"), str("value")) { ctx, args ->
            requireSession(ctx)
            val settings = DeviceSettingsService.getInstance(ctx)
            val value = args.string("value")
            fun on() = when (value.lowercase()) { "on", "true", "yes", "1" -> true; "off", "false", "no", "0" -> false; else -> throw ToolError("Use on or off.") }
            when (args.string("setting").lowercase()) {
                "text_size" -> settings.setTextSize(TextSize.entries.firstOrNull { it.name.equals(value, true) } ?: throw ToolError("Use ${TextSize.entries.joinToString { it.name.lowercase() }}."))
                "contrast" -> settings.setIncreaseContrast(on())
                "reduce_motion" -> settings.setReduceMotion(on())
                "locale" -> if (value.equals("reset", true)) settings.resetLocale() else settings.setLocale(value)
                "location" -> {
                    val (lat, lng) = value.split(",").map { it.trim().toDoubleOrNull() ?: throw ToolError("Use \"latitude,longitude\".") }.takeIf { it.size == 2 } ?: throw ToolError("Use \"latitude,longitude\".")
                    settings.setLocation(lat, lng)
                }
                "clean_status_bar" -> settings.setCleanStatusBar(on())
                "permission" -> {
                    val (name, action) = value.split(":").takeIf { it.size == 2 } ?: throw ToolError("Use <name>:grant|revoke|reset.")
                    settings.setPermission(
                        AppPermission.entries.firstOrNull { it.name.equals(name, true) } ?: throw ToolError("Unknown permission $name."),
                        PermissionAction.entries.firstOrNull { it.name.equals(action, true) } ?: throw ToolError("Use grant, revoke or reset."),
                    )
                }
                "biometric" -> settings.biometricScan(value.equals("match", true))
                "biometric_enrolled" -> settings.setBiometricEnrolled(on())
                "clipboard" -> settings.pasteToDevice(Secrets.of(ctx).fill(value))
                "open_url" -> settings.openUrl(value)
                else -> throw ToolError("Unknown setting ${args.string("setting")}.")
            }
            "Set ${args.string("setting")} to $value."
        },

        tool("rn_device_clipboard", "Reads the text on the device's clipboard, such as a code, an ID or a link the app copied (a simulator or an Android emulator). To put text on it, use rn_device_settings with setting clipboard.") { ctx, _ ->
            requireSession(ctx)
            DeviceSettingsService.getInstance(ctx).readClipboard().ifEmpty { "The clipboard holds no text." }
        },

        tool("rn_performance", "Performance of the running app. monitor: samples for the given seconds and returns JS frame rate, JS thread load, heap, longest frame, UI frame rate and jank (Android), CPU and memory, plus commits slower than a frame. renders: records React renders for the given seconds (interact meanwhile) and returns the slowest components with why they rendered. startup: the measured launch times. For where JavaScript time goes, use rn_cpu_profile.",
            str("mode", "monitor, renders or startup", "monitor"),
            int("seconds", "How long to measure", 5)) { ctx, args ->
            val perf = PerformanceService.getInstance(ctx)
            val seconds = args.int("seconds").coerceIn(1, 120)
            when (args.string("mode").lowercase()) {
                "monitor" -> {
                    requireApp(ctx)
                    val wasRunning = perf.running.value
                    val since = System.currentTimeMillis()
                    perf.start()
                    delay(seconds * 1000L)
                    if (!wasRunning) perf.stop()
                    val points = perf.points.value.filter { it.time >= since }
                    fun stat(name: String, values: List<Double>, unit: String) =
                        if (values.isEmpty()) null else "$name: avg %.1f, min %.1f, max %.1f".format(Locale.ROOT, values.average(), values.min(), values.max()) + " $unit"
                    listOfNotNull(
                        "${points.size} samples over $seconds s",
                        stat("JS fps", points.mapNotNull { it.jsFps?.toDouble() }, "fps"),
                        stat("JS thread load", points.mapNotNull { it.jsLoad?.times(100) }, "%"),
                        stat("Longest JS frame", points.mapNotNull { it.longestFrameMs }, "ms"),
                        stat("JS heap", points.mapNotNull { it.heapMb }, "MB"),
                        stat("UI fps", points.mapNotNull { it.uiFps }, "fps"),
                        stat("Jank", points.mapNotNull { it.jank?.times(100) }, "%"),
                        stat("CPU", points.mapNotNull { it.cpu }, "% of a core"),
                        stat("Memory", points.mapNotNull { it.memoryMb }, "MB"),
                    ).joinToString("\n") + perf.slow.value.filter { it.time >= since }.sortedByDescending { it.ms }.take(10).joinToString("") { c ->
                        "\nSlow commit ${ms(c.ms)}: " + c.components.take(5).joinToString { "${it.name} ${ms(it.ms)}" }
                    }
                }
                "renders" -> {
                    requireApp(ctx)
                    if (!perf.startProfile()) throw ToolError("The app could not start recording renders.")
                    delay(seconds * 1000L)
                    val profile = perf.stopProfile() ?: throw ToolError("The app returned no render profile.")
                    val inspector = InspectorService.getInstance(ctx)
                    "${profile.commits} commits in %.1f s\n".format(Locale.ROOT, profile.seconds) +
                        profile.components.sortedByDescending { it.totalMs }.take(25).map { c -> c to c.site?.let { runCatching { inspector.location(it) }.getOrNull() } }.joinToString("\n") { (c, site) ->
                            "${c.name}\t${c.renders} renders\ttotal ${ms(c.totalMs)}\tmax ${ms(c.maxMs)}\twhy ${c.reasons.entries.joinToString { "${it.key} ×${it.value}" }}\t${where(site)}"
                        }
                }
                "startup" -> StartupService.getInstance(ctx).runs.value.takeLast(20).joinToString("\n") { r ->
                    "${java.time.Instant.ofEpochMilli(r.time)}\t${r.device}\tnative ${r.nativeMs ?: "-"} ms\tbundle ${r.bundleMs ?: "-"} ms\tfirst screen ${r.screenMs ?: "-"} ms\ttotal ${r.totalMs ?: "-"} ms"
                }.ifEmpty { "No launches measured yet: run the app with rn_run_app." }
                else -> throw ToolError("Use mode monitor, renders or startup.")
            }
        },

        tool("rn_app_tools", "The commands and panels the app registered for debugging with command() and panel() from dockside-preview: each command with its description and arguments (run one with rn_app_command), each panel with its description (read one with rn_app_panel).") { ctx, _ ->
            requireApp(ctx)
            val tools = dev.dockside.apptools.AppToolsService.getInstance(ctx).list() ?: throw ToolError("The app is not connected. Run it first.")
            if (tools.isEmpty) return@tool "The app registers no commands or panels. It can with command(name, handler, { args }) and panel(name, read) from the dockside-preview package."
            buildString {
                tools.commands.forEach { c ->
                    append("command\t${c.name}\t${c.description}\t${where(c.location)}\n")
                    c.args.forEach { a -> append("    ${a.name}: ${a.type}${if (a.choices.isEmpty()) "" else " (${a.choices.joinToString("|")})"}${a.default?.let { " = $it" }.orEmpty()}${if (a.description.isEmpty()) "" else "  ${a.description}"}\n") }
                }
                tools.panels.forEach { p -> append("panel\t${p.name}\t${p.description}\t${where(p.location)}\n") }
            }.trimEnd()
        },

        tool("rn_app_command", "Runs a command the app registered (see rn_app_tools), e.g. log in as a test user or clear the cart, and returns what it returned as JSON.",
            str("name", "The command's name, as rn_app_tools lists it"),
            str("args", "JSON object of its arguments, e.g. {\"email\": \"a@b.c\"}", "{}")) { ctx, args ->
            requireApp(ctx)
            val service = dev.dockside.apptools.AppToolsService.getInstance(ctx)
            val tools = service.list() ?: throw ToolError("The app is not connected. Run it first.")
            val command = tools.commands.firstOrNull { it.name.equals(args.string("name"), ignoreCase = true) }
                ?: throw ToolError("No command ${args.string("name")}. Commands: ${tools.commands.joinToString { it.name }.ifEmpty { "none" }}")
            val given = json(args.string("args").ifBlank { "{}" }, "args") as? JsonObject ?: throw ToolError("args must be a JSON object.")
            given.keys.firstOrNull { k -> command.args.none { it.name == k } }?.let { throw ToolError("${command.name} has no argument $it: ${command.args.joinToString { a -> a.name }.ifEmpty { "it takes none" }}") }
            val values = command.args.mapNotNull { a ->
                val raw = given[a.name] as? JsonPrimitive ?: return@mapNotNull null
                a.name to (dev.dockside.apptools.AppToolsService.value(a, raw.content) ?: throw ToolError("${a.name} must be a ${a.type}."))
            }.toMap()
            val answer = service.run(command, values)
            if (answer.ok) Secrets.of(ctx).hideAndCut(answer.value.toString(), 100_000) else throw ToolError("${command.name} failed: ${answer.error}")
        },

        tool("rn_app_panel", "Reads a panel the app registered (see rn_app_tools): its data now, as JSON.",
            str("name", "The panel's name, as rn_app_tools lists it")) { ctx, args ->
            requireApp(ctx)
            val service = dev.dockside.apptools.AppToolsService.getInstance(ctx)
            val tools = service.list() ?: throw ToolError("The app is not connected. Run it first.")
            val panel = tools.panels.firstOrNull { it.name.equals(args.string("name"), ignoreCase = true) }
                ?: throw ToolError("No panel ${args.string("name")}. Panels: ${tools.panels.joinToString { it.name }.ifEmpty { "none" }}")
            val answer = service.read(panel)
            if (answer.ok) Secrets.of(ctx).hideAndCut(answer.value.toString(), 100_000) else throw ToolError("${panel.name} could not be read: ${answer.error}")
        },

        tool("rn_timeline", "What happened in the app recently, on one time axis, oldest first: touches, keys and buttons (from the user or an agent), route changes, launches and reloads, console logs, network requests, state actions, slow frames, errors and crashes. Times are seconds before now. details adds each event's details; report also saves a bug report (one HTML file with the last 30 seconds of video and these events) and returns its path.",
            int("seconds", "How far back to look", 30),
            str("lanes", "Only these kinds, comma separated (input, route, app, logs, network, state, slow frames, errors); empty for all", ""),
            bool("details", "Include each event's details", false),
            bool("report", "Also save a bug report HTML file", false)) { ctx, args ->
            val timeline = dev.dockside.timeline.TimelineService.getInstance(ctx)
            val seconds = args.int("seconds").coerceIn(1, 3600)
            val wanted = args.string("lanes").split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val now = System.currentTimeMillis()
            val events = timeline.events(now - seconds * 1000L, now, Secrets.of(ctx)::hide).filter { wanted.isEmpty() || it.lane.label.lowercase() in wanted || it.lane.name.lowercase() in wanted }
            val text = dev.dockside.timeline.TimelineService.describe(events, now, args.boolean("details"))
            if (!args.boolean("report")) return@tool text
            // An agent can open the file: what is hidden in its answers is hidden in it, and in its name, before it goes into the page.
            val secrets = Secrets.of(ctx)
            val hidden = timeline.capture(maxOf(seconds, 30)).withTexts(secrets::hide)
            val dir = java.io.File(Dockside.host.systemDir, "dockside/bug-reports/${ctx.key}")
            val file = java.io.File(dir, dev.dockside.timeline.BugReport.defaultName(hidden))
            val network = dev.dockside.network.NetworkService.getInstance(ctx)
            val requests = network.all().associateBy { it.id }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                dev.dockside.timeline.BugReport.write(hidden, file) { id -> requests[id]?.let { secrets.hide(dev.dockside.timeline.BugReport.requestDetail(it, ctx.root, secrets::hide)) } }
            }
            "$text\n\nBug report saved: ${file.path}"
        },

        tool("rn_cpu_profile", "Profiles where the app's JavaScript thread spends its time (Hermes sampling profiler) for the given seconds; interact with the app meanwhile (or start with action start, interact, then call with action stop). Returns the busiest functions by self and total time with file:line, time by package, and the hottest call paths; the profile is also saved as a .cpuprofile file and shown as a flame graph in the Performance tab.",
            int("seconds", "How long to profile (with action profile)", 5),
            str("action", "profile (for the given seconds), start or stop", "profile"),
            int("limit", "Functions to list per section", 25)) { ctx, args ->
            requireApp(ctx)
            val profiler = dev.dockside.perf.CpuProfiler.getInstance(ctx)
            val profile = when (args.string("action").lowercase()) {
                "profile" -> profiler.profileFor(args.int("seconds").coerceIn(1, 300) * 1000L)
                "start" -> return@tool if (profiler.start()) "Profiling. Interact with the app, then call rn_cpu_profile with action stop." else throw ToolError(profiler.error.value ?: "Could not start profiling.")
                "stop" -> if (!profiler.recording.value) throw ToolError("Not profiling: call with action start first.") else profiler.stop()
                else -> throw ToolError("Use action profile, start or stop.")
            } ?: throw ToolError(profiler.error.value ?: "No profile.")
            dev.dockside.perf.CpuProfiler.describe(profile, args.int("limit").coerceIn(5, 200))
        },

        tool("rn_memory","Finds what grows in the JS heap: baseline takes a heap snapshot; do the action that may leak (e.g. open and close a screen) and call compare, which lists the object groups that grew, with retaining paths.",
            str("action", "baseline or compare")) { ctx, args ->
            requireApp(ctx)
            val perf = PerformanceService.getInstance(ctx)
            when (args.string("action").lowercase()) {
                "baseline" -> if (perf.heapBaseline()) "Baseline taken. Do the action, then call compare." else throw ToolError("Could not take a heap snapshot.")
                "compare" -> {
                    val growth = perf.heapCompare() ?: throw ToolError("Take a baseline first.")
                    growth.joinToString("\n") { g ->
                        "${g.group}\t+${g.count} objects\t+${g.bytes} bytes${g.site?.let { "\t${where(it)}" }.orEmpty()}${g.path?.let { "\n    retained by ${it.joinToString(" ← ")}" }.orEmpty()}"
                    }.ifEmpty { "Nothing grew." }
                }
                else -> throw ToolError("Use baseline or compare.")
            }
        },
    )

    private suspend fun appFiles(ctx: DocksideContext, files: AppFiles, path: String, maxChars: Int): String {
        val clean = AppFiles.clean(path)
        // The folder it is in knows whether it is a file.
        val listing = if (clean.isEmpty()) null else files.listing(clean.substringBeforeLast('/', ""))
        val entry = if (listing == null) null else listing.entries.firstOrNull { it.path == clean } ?: throw ToolError("The app has no $clean.")
        if (entry == null || entry.folder) {
            val all = files.list(clean)
            return buildString {
                all.take(MOST_FILES).forEach { append(if (it.folder) "${it.path}/\n" else "${it.path}\t${it.size} bytes\t${java.time.Instant.ofEpochMilli(it.modifiedMillis)}\n") }
                if (all.size > MOST_FILES) append("… ${all.size - MOST_FILES} more\n")
            }.trimEnd().ifEmpty { "The folder is empty." }
        }
        return withContext(Dispatchers.IO) { handOver(files.copy(clean, files.place(clean), listing?.source), Secrets.of(ctx), maxChars) }
    }

    /** The text of [copy], or where it is. It is read by the agent either way, so secrets are hidden in it too, and one that cannot be changed is not left there. */
    internal fun handOver(copy: File, secrets: Secrets, maxChars: Int): String {
        val text = if (copy.length() > MOST_TEXT) null else textOf(copy.readBytes())
        val hidden = text?.let(secrets::hide)
        if (hidden != null && hidden.length <= maxChars) {
            copy.delete()
            return hidden.ifEmpty { "The file is empty." }
        }
        if (hidden == null && secrets.showIn(copy)) {
            copy.delete()
            return "${copy.name} holds a secret, which can only be hidden in a text of up to 32 MB: it was not copied. The user can save it, with Files in Dockside's Storage tab."
        }
        if (hidden != text) copy.writeText(hidden.orEmpty())
        copy.setReadOnly()
        return "Copied to ${copy.path} (${copy.length()} bytes)." + if (hidden != text) " Secrets show in it as their names." else ""
    }

    /** [bytes] as text, or null when they are not. */
    internal fun textOf(bytes: ByteArray): String? = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()?.takeIf { '\u0000' !in it }

    private const val MOST_FILES = 500
    /** Bytes of a file that are read as one text. */
    private const val MOST_TEXT = 32L * 1024 * 1024
}
