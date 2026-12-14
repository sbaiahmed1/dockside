package dev.dockside.eas

import kotlin.time.Duration.Companion.milliseconds
import dev.dockside.util.Cli
import dev.dockside.core.host.Dockside
import dev.dockside.cdp.CdpClient
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.project.AppRunner
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProjectDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException

/**
 * Expo Application Services from the IDE, through the EAS CLI's JSON output: builds and updates of
 * the project, starting a build, publishing an update. Needs an Expo account (`eas login`).
 */
class EasService(private val ctx: DocksideContext) {
    data class Build(val id: String, val platform: String, val status: String, val profile: String?, val appVersion: String?, val createdAt: String?, val artifact: String?, val error: String?)

    data class Update(val id: String, val group: String?, val branch: String?, val message: String?, val platform: String?, val createdAt: String?, val runtimeVersion: String?)

    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        data class Failed(val message: String) : Result<Nothing>
    }

    private val _account = MutableStateFlow<String?>(null)

    /** The Expo account the CLI is logged in with (null: not logged in, or not checked yet). */
    val account: StateFlow<String?> = _account.asStateFlow()

    private fun root(): File? = (AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx))?.root

    /** Runs the EAS CLI (the project's, or eas-cli from npm) in the app's folder. */
    private suspend fun eas(vararg args: String, timeoutMs: Int = 120_000): Pair<Int, String> = withContext(Dispatchers.IO) {
        val app = AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx) ?: return@withContext -1 to "No React Native app in this project."
        val commands = NodeCommands(ctx, app)
        val local = commands.resolve("node_modules/eas-cli/bin/run")
        val line = if (local != null) commands.script("node_modules/eas-cli/bin/run", *args, env = ENV)
        else {
            val npx = commands.bin("npx") ?: return@withContext -1 to NO_NPX
            commands.command(listOf(npx, "--yes", "eas-cli@latest") + args, ENV)
        }
        val output = try {
            Cli.run(line.command, timeoutMs.milliseconds, line.workDir, Dockside.host.shellEnvironment() + line.env)
        } catch (e: IOException) {
            return@withContext -1 to "Could not start ${line.command.first()}: ${e.message}"
        }
        output.exitCode to output.stdout.ifBlank { output.stderr }
    }

    suspend fun whoami(): String? {
        val (code, out) = eas("whoami")
        return accountOf(code, out).also { _account.value = it }
    }

    /** The build profiles of eas.json (development, preview, production…). */
    fun profiles(): List<String> = root()?.let { profilesOf(File(it, "eas.json")) }.orEmpty()

    suspend fun builds(limit: Int = 15): Result<List<Build>> {
        val (code, out) = eas("build:list", "--json", "--non-interactive", "--limit", limit.toString())
        return if (code == 0) runCatching { Result.Ok(parseBuilds(jsonPart(out))) }.getOrElse { Result.Failed("Unreadable answer: ${out.take(300)}") }
        else Result.Failed(problem(out))
    }

    suspend fun updates(limit: Int = 15): Result<List<Update>> {
        val (code, out) = eas("update:list", "--all", "--json", "--non-interactive", "--limit", limit.toString())
        return if (code == 0) runCatching { Result.Ok(parseUpdates(jsonPart(out))) }.getOrElse { Result.Failed("Unreadable answer: ${out.take(300)}") }
        else Result.Failed(problem(out))
    }

    /** Starts a build on EAS (does not wait for it): the new builds. */
    suspend fun startBuild(platform: String, profile: String): Result<List<Build>> {
        val (code, out) = eas("build", "--platform", platform, "--profile", profile, "--non-interactive", "--no-wait", "--json", timeoutMs = 15 * 60_000)
        return if (code == 0) runCatching { Result.Ok(parseBuilds(jsonPart(out))) }.getOrElse { Result.Failed(out.takeLast(500)) }
        else Result.Failed(problem(out))
    }

    /** Publishes an over-the-air update to [branch]. */
    suspend fun publishUpdate(branch: String, message: String): Result<List<Update>> {
        val (code, out) = eas("update", "--branch", branch, "--message", message, "--non-interactive", "--json", timeoutMs = 15 * 60_000)
        return if (code == 0) runCatching { Result.Ok(parseUpdates(jsonPart(out))) }.getOrElse { Result.Failed(out.takeLast(500)) }
        else Result.Failed(problem(out))
    }

    companion object : ServiceKey<EasService>(::EasService) {
        private val ENV = mapOf("EXPO_NO_TELEMETRY" to "1", "EAS_NO_VCS" to "1", "CI" to "1")

        const val NO_NPX = "npx not found: install Node.js, or choose its interpreter in Settings | Languages & Frameworks | Node.js."

        fun profilesOf(easJson: File): List<String> = runCatching {
            (CdpClient.json.parseToJsonElement(easJson.readText()).jsonObject["build"] as? JsonObject)?.keys?.toList()
        }.getOrNull().orEmpty()

        /**
         * The account name in `eas whoami`'s output: its first line (recent CLIs print the email on the next one),
         * after any npm or update notices; null when not logged in.
         */
        fun accountOf(code: Int, out: String): String? {
            val name = out.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("npm ") && !it.startsWith("★") }
            return if (code == 0 && name != null && !name.startsWith("Not logged in")) name.substringBefore(" ") else null
        }

        /** The CLI's reason, shortened (not logged in, no project id, …). */
        fun problem(out: String): String {
            val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("npm warn") }
            return when {
                lines.any { "logged in" in it.lowercase() || "eas login" in it || "account is required" in it.lowercase() } -> "Not logged in to Expo: run `npx eas-cli login` in a terminal, then refresh."
                lines.any { "projectId" in it || "eas init" in it } -> "The app is not linked to an EAS project: run `npx eas-cli init` (and `eas build:configure`)."
                else -> lines.takeLast(4).joinToString(" ")
            }
        }

        /** The JSON in the CLI's output (it can print notices before it). */
        fun jsonPart(out: String): JsonElement {
            val start = listOf(out.indexOf('['), out.indexOf('{')).filter { it >= 0 }.minOrNull() ?: error("no JSON")
            return CdpClient.json.parseToJsonElement(out.substring(start))
        }

        private fun JsonObject.str(vararg path: String): String? {
            var e: JsonElement? = this
            for (p in path) e = (e as? JsonObject)?.get(p)
            return (e as? JsonPrimitive)?.contentOrNull
        }

        fun parseBuilds(json: JsonElement): List<Build> = (json as? JsonArray ?: JsonArray(listOf(json))).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            Build(
                id = o.str("id") ?: return@mapNotNull null,
                platform = o.str("platform")?.lowercase() ?: "?",
                status = o.str("status")?.lowercase() ?: "?",
                profile = o.str("buildProfile"),
                appVersion = o.str("appVersion"),
                createdAt = o.str("createdAt"),
                artifact = o.str("artifacts", "buildUrl") ?: o.str("artifacts", "applicationArchiveUrl"),
                error = o.str("error", "message"),
            )
        }

        fun parseUpdates(json: JsonElement): List<Update> {
            val items = when (json) {
                is JsonArray -> json
                is JsonObject -> (json["currentPage"] as? JsonArray) ?: JsonArray(listOf(json))
                else -> JsonArray(emptyList())
            }
            return items.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                Update(
                    id = o.str("id") ?: return@mapNotNull null,
                    group = o.str("group"),
                    branch = o.str("branch") ?: o.str("branchName"),
                    message = o.str("message"),
                    platform = o.str("platform") ?: o.str("platforms"),
                    createdAt = o.str("createdAt"),
                    runtimeVersion = o.str("runtimeVersion"),
                )
            }
        }
    }
}
