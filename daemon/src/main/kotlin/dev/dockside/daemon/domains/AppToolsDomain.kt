package dev.dockside.daemon.domains

import dev.dockside.apptools.AppArg
import dev.dockside.apptools.AppCommand
import dev.dockside.apptools.AppResult
import dev.dockside.apptools.AppTools
import dev.dockside.apptools.AppToolsService
import dev.dockside.cdp.StackFrame
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.AppArgInfo
import dev.dockside.daemon.protocol.AppCommandInfo
import dev.dockside.daemon.protocol.AppPanelInfo
import dev.dockside.daemon.protocol.AppToolResult
import dev.dockside.daemon.protocol.AppToolsList
import dev.dockside.daemon.protocol.AppToolsProtocol
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.runtime.RuntimeBridge
import kotlinx.serialization.json.JsonPrimitive

/** The app's own commands and panels (docs/vscode/understand/app-tab.md). */
class AppToolsDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = AppToolsService.getInstance(context())

    /** The last list read, so a run needs no new one unless the app registered something since. */
    @Volatile private var known: AppTools? = null

    private suspend fun tools(): AppTools? = service().list().also { known = it }

    override fun register(connection: RpcConnection) {
        connection.handle(AppToolsProtocol.list) {
            val tools = tools() ?: return@handle AppToolsList(error = NOT_CONNECTED)
            AppToolsList(tools.commands.map(::commandOf), tools.panels.map { AppPanelInfo(it.name, it.description, locationOf(it.location)) })
        }
        connection.handle(AppToolsProtocol.run) { p ->
            if (notConnected()) return@handle AppToolResult(false, error = NOT_CONNECTED)
            val command = known?.commands?.find { it.name == p.name } ?: tools()?.commands?.find { it.name == p.name }
                ?: return@handle AppToolResult(false, error = "The app has no command \"${p.name}\".")
            val values = values(command, p.args).getOrElse { return@handle AppToolResult(false, error = it.message) }
            resultOf(service().run(command, values))
        }
        connection.handle(AppToolsProtocol.read) { p ->
            if (notConnected()) return@handle AppToolResult(false, error = NOT_CONNECTED)
            val panel = known?.panels?.find { it.name == p.name } ?: tools()?.panels?.find { it.name == p.name }
                ?: return@handle AppToolResult(false, error = "The app has no panel \"${p.name}\".")
            resultOf(service().read(panel))
        }
    }

    private fun notConnected() = RuntimeBridge.getInstance(context()).client == null

    /** No events: the view reads again when the app connects (`debugger/state`) and on Refresh. */
    override fun start(ctx: DocksideContext, events: EventHub) = Unit

    companion object {
        const val NOT_CONNECTED = "Run the app to see its commands and panels"

        fun commandOf(c: AppCommand) = AppCommandInfo(c.name, c.description, c.args.map(::argOf), locationOf(c.location))

        fun argOf(a: AppArg) = AppArgInfo(a.name, a.type, a.default?.content, a.description, a.choices)

        fun locationOf(f: StackFrame?) = f?.let { SourceLocation(it.file, it.line, it.column) }

        fun resultOf(r: AppResult) =
            if (r.ok) AppToolResult(true, r.value?.toString()) else AppToolResult(false, error = r.error ?: "Failed.")

        /** The typed texts as the arguments' types, as the plugin's form reads them: an empty number or boolean is left to its default. */
        fun values(command: AppCommand, texts: Map<String, String>): Result<Map<String, JsonPrimitive>> {
            val out = HashMap<String, JsonPrimitive>()
            for (arg in command.args) {
                val text = texts[arg.name] ?: continue
                if (text.isEmpty() && arg.type != "string") continue
                out[arg.name] = AppToolsService.value(arg, text) ?: return Result.failure(IllegalArgumentException("${arg.name} must be a ${arg.type}."))
            }
            return Result.success(out)
        }
    }
}
