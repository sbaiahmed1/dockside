package dev.dockside.apptools

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.inspector.StackParsing
import dev.dockside.runtime.RuntimeBridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** An argument of an app command: [type] is string, number or boolean. */
data class AppArg(val name: String, val type: String, val default: JsonPrimitive?, val description: String, val choices: List<String>)

/** A command the app registered with `command()` from dockside-preview. */
data class AppCommand(val name: String, val description: String, val args: List<AppArg>, val location: StackFrame?)

/** Data the app registered with `panel()`. */
data class AppPanel(val name: String, val description: String, val location: StackFrame?)

data class AppTools(val commands: List<AppCommand>, val panels: List<AppPanel>) {
    val isEmpty: Boolean get() = commands.isEmpty() && panels.isEmpty()
}

/** What a command returned, or a panel's data: [value] when it worked, [error] otherwise. */
data class AppResult(val value: JsonElement?, val error: String?) {
    val ok: Boolean get() = error == null
}

/**
 * The commands and panels the running app registered with dockside-preview's `command()` and
 * `panel()`: the app's own debugging tools, run and read from the IDE and by AI agents.
 */
@Service(Service.Level.PROJECT)
class AppToolsService(private val project: Project) {
    private val bridge get() = RuntimeBridge.getInstance(project)

    /** What the app registered (empty when it uses neither); null when the app is not connected. */
    suspend fun list(): AppTools? {
        if (bridge.client == null) return null
        val raw = runCatching { bridge.evaluate("globalThis.__DOCKSIDE_APP__ ? globalThis.__DOCKSIDE_APP__.list() : null") }.getOrNull() as? JsonObject
            ?: return AppTools(emptyList(), emptyList())
        val (commands, panels) = parse(raw)
        // The registering lines, mapped to the source.
        val sites = ((raw["commands"] as? JsonArray).orEmpty() + (raw["panels"] as? JsonArray).orEmpty())
            .map { (it as? JsonObject)?.get("callSite").str()?.let { s -> StackParsing.parse(s).firstOrNull() } }
        val known = sites.filterNotNull().distinct()
        val mapped = bridge.symbolicator?.takeIf { known.isNotEmpty() }?.let { runCatching { it.symbolicate(known) }.getOrNull() } ?: known
        val byFrame = known.zip(mapped).toMap()
        fun at(i: Int) = sites.getOrNull(i)?.let { byFrame[it] }?.takeIf { it.file.startsWith("/") }
        return AppTools(
            commands.mapIndexed { i, c -> c.copy(location = at(i)) },
            panels.mapIndexed { i, p -> p.copy(location = at(commands.size + i)) },
        )
    }

    /** Runs a command with [args] (by name; missing ones take their default). */
    suspend fun run(command: AppCommand, args: Map<String, JsonPrimitive>): AppResult {
        val values = JsonObject(command.args.mapNotNull { a -> (args[a.name] ?: a.default)?.let { a.name to it } }.toMap())
        dev.dockside.timeline.TimelineService.getInstance(project).note(dev.dockside.timeline.Lane.APP, "Command: ${command.name}", values.takeIf { it.isNotEmpty() }?.toString())
        return call("\"run\", ${JsonPrimitive(command.name)}, $values", "result")
    }

    suspend fun read(panel: AppPanel): AppResult = call("\"read\", ${JsonPrimitive(panel.name)}", "data")

    /**
     * Starts the call in the app and asks for its answer until it is there: Hermes does not wait
     * for a promise in an evaluation, and a command may take a while (a sign-in, a download).
     */
    private suspend fun call(arguments: String, key: String): AppResult {
        if (bridge.client == null) return AppResult(null, "The app is not connected. Run it first.")
        fun text(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
        return try {
            val ticket = text(bridge.evaluate("globalThis.__DOCKSIDE_APP__ ? globalThis.__DOCKSIDE_APP__.start($arguments) : null"))
                ?: return AppResult(null, "The app has no commands or panels any more (it reloaded?).")
            val answer = kotlinx.coroutines.withTimeoutOrNull(TIMEOUT_MS) {
                var wait = 50L
                while (true) {
                    text(bridge.evaluate("globalThis.__DOCKSIDE_APP__ ? globalThis.__DOCKSIDE_APP__.take(${JsonPrimitive(ticket)}) : null"))?.let { return@withTimeoutOrNull it }
                    kotlinx.coroutines.delay(wait)
                    wait = (wait * 2).coerceAtMost(500)
                }
                @Suppress("UNREACHABLE_CODE") ""
            } ?: return AppResult(null, "No answer after ${TIMEOUT_MS / 1000} seconds.")
            answer(answer, key)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppResult(null, e.message ?: "The app did not answer.")
        }
    }

    companion object {
        private const val TIMEOUT_MS = 60_000L

        fun getInstance(project: Project): AppToolsService = project.service()

        /** The app's list, without locations. */
        fun parse(raw: JsonObject): Pair<List<AppCommand>, List<AppPanel>> {
            val commands = (raw["commands"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                AppCommand(
                    name = o["name"].str() ?: return@mapNotNull null,
                    description = o["description"].str().orEmpty(),
                    args = (o["args"] as? JsonArray).orEmpty().mapNotNull { a ->
                        val arg = a as? JsonObject ?: return@mapNotNull null
                        AppArg(
                            name = arg["name"].str() ?: return@mapNotNull null,
                            type = arg["type"].str()?.takeIf { it in setOf("string", "number", "boolean") } ?: "string",
                            default = arg["default"] as? JsonPrimitive,
                            description = arg["description"].str().orEmpty(),
                            choices = (arg["choices"] as? JsonArray).orEmpty().mapNotNull { it.str() },
                        )
                    },
                    location = null,
                )
            }
            val panels = (raw["panels"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                AppPanel(o["name"].str() ?: return@mapNotNull null, o["description"].str().orEmpty(), null)
            }
            return commands to panels
        }

        /** The app's answer (`{"ok":true,"result":…}` or `{"ok":false,"error":"…"}`) as a result. */
        fun answer(text: String, key: String): AppResult {
            val o = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return AppResult(null, "The app answered something unreadable.")
            return if ((o["ok"] as? JsonPrimitive)?.booleanOrNull == true) AppResult(o[key] ?: kotlinx.serialization.json.JsonNull, null)
            else AppResult(null, o["error"].str() ?: "The command failed.")
        }

        /** A form or tool value as the argument's type; null when it does not fit. */
        fun value(arg: AppArg, text: String): JsonPrimitive? = when (arg.type) {
            "number" -> text.trim().toDoubleOrNull()?.let { if (it % 1.0 == 0.0 && kotlin.math.abs(it) < 1e15) JsonPrimitive(it.toLong()) else JsonPrimitive(it) }
            "boolean" -> text.trim().lowercase().toBooleanStrictOrNull()?.let(::JsonPrimitive)
            else -> JsonPrimitive(text)
        }

        private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()
    }
}
