package dev.dockside.daemon

import dev.dockside.a11y.HeadlessAudit
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.InMemorySecretStore
import dev.dockside.core.settings.InMemorySettingsStore
import dev.dockside.core.settings.ProjectSettings
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * `dockside-daemon a11y <project> …`: the accessibility audit for CI, without an editor (it replaces the
 * JetBrains `dockside-a11y` app starter; docs/vscode/foundations/daemon-packaging.md, "Command-line subcommands").
 * The daemon's own options (`--sim-helper`, `--data-dir`, `--log-dir`) may come anywhere; the rest are
 * [HeadlessAudit]'s. Exit codes are its own: 0 clean, 1 failing issues, 2 wrong arguments, 3 not audited.
 */
object AuditCommand {
    const val USAGE = "Usage: dockside-daemon a11y <project> [--platform ios|android] [--device <name or id>] [--scope screen|full|all]\n" +
        "         [--route <path>] [--preview <title>] [--out <dir>] [--metro-port <port>] [--fail-on error|warning|none]\n" +
        "         [--sim-helper <path>] [--data-dir <dir>] [--log-dir <dir>]"

    private val DAEMON_OPTIONS = setOf("--sim-helper", "--data-dir", "--log-dir")

    /** The daemon's options and the audit's arguments, apart. */
    fun split(args: List<String>): Pair<List<String>, List<String>> {
        val daemon = mutableListOf<String>()
        val audit = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val name = args[i].substringBefore('=')
            when {
                name !in DAEMON_OPTIONS -> audit += args[i]
                '=' in args[i] -> daemon += listOf(name, args[i].substringAfter('='))
                else -> {
                    daemon += args[i]
                    args.getOrNull(++i)?.let { daemon += it }
                }
            }
            i++
        }
        return daemon to audit
    }

    fun run(args: List<String>, log: (String) -> Unit = ::println): Int {
        val (daemonArgs, auditArgs) = split(args)
        val options = try {
            DaemonOptions.parse(daemonArgs)
        } catch (e: IllegalArgumentException) {
            log("${e.message}\n$USAGE")
            return 2
        }
        val (audit, problem) = HeadlessAudit.parse(auditArgs, System.getProperty("user.dir"))
        if (audit == null) {
            log("$problem\n$USAGE")
            return 2
        }
        val root = File(audit.project)
        if (!root.isDirectory) {
            log("$root is not a folder.")
            return 2
        }
        DaemonHost.configure(options)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Dockside audit"))
        val key = Daemon.projectKey(root)
        // Editor-less: edits go to disk, notices to the log, and no debugger is attached to stop the app.
        val ctx = DocksideContext(
            name = root.name,
            root = root,
            kv = FileKeyValueStore(Daemon.projectState(options, key)),
            secrets = InMemorySecretStore(),
            key = key,
            settings = InMemorySettingsStore(ProjectSettings().migrated()),
            scope = scope,
        )
        return try {
            runBlocking { HeadlessAudit.run(ctx, audit, log) }
        } catch (e: Exception) {
            log("The audit failed: $e")
            3
        } finally {
            runCatching { ctx.close() }
            DaemonHost.runShutdownActions()
            scope.cancel()
        }
    }
}
