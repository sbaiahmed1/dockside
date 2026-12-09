package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** An argument of an app command: [type] "string", "number" or "boolean"; [default] as text ("3", "true"). */
@Serializable
data class AppArgInfo(
    val name: String,
    val type: String,
    val default: String? = null,
    val description: String = "",
    val choices: List<String> = emptyList(),
)

/** A command the app registered with `command()`; [location] is the registering line. */
@Serializable
data class AppCommandInfo(val name: String, val description: String = "", val args: List<AppArgInfo> = emptyList(), val location: SourceLocation? = null)

/** Data the app registered with `panel()`. */
@Serializable
data class AppPanelInfo(val name: String, val description: String = "", val location: SourceLocation? = null)

/** What the app registered; [error] when the app is not connected. */
@Serializable
data class AppToolsList(
    val commands: List<AppCommandInfo>? = null,
    val panels: List<AppPanelInfo>? = null,
    val error: String? = null,
)

/** [args] by name, as typed: each is read as its argument's type; a missing or empty one takes its default. */
@Serializable
data class AppRunParams(val name: String, val args: Map<String, String> = emptyMap())

@Serializable
data class AppReadParams(val name: String)

/** What a command returned, or a panel's data, as JSON text in [value]; [error] otherwise. */
@Serializable
data class AppToolResult(val ok: Boolean, val value: String? = null, val error: String? = null)

/** The app's own commands and panels from dockside-preview (docs/vscode/understand/app-tab.md). No events. */
object AppToolsProtocol {
    val list = Method("appTools.list", EMPTY, AppToolsList.serializer())
    val run = Method("appTools.run", AppRunParams.serializer(), AppToolResult.serializer())
    val read = Method("appTools.read", AppReadParams.serializer(), AppToolResult.serializer())

    val all = listOf(list, run, read)
}
