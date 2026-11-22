package dev.tandem.project

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.tandem.device.DevicePlatform
import dev.tandem.util.Cli
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes

/**
 * Remembers the native fingerprint each device's installed build was made from, so unchanged
 * native code is not rebuilt. Fingerprints come from `@expo/fingerprint` (works for bare projects
 * too) or a custom command.
 */
class BuildCache(private val project: Project, private val app: RnProject) {
    private val file: File by lazy {
        val key = MessageDigest.getInstance("SHA-256").digest(app.root.canonicalPath.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
        File(PathManager.getSystemPath(), "tandem/builds/$key.json")
    }

    /** The current native fingerprint, or null when it cannot be computed (always rebuild then). */
    suspend fun fingerprint(platform: DevicePlatform): String? {
        val settings = TandemSettings.getInstance(project).state
        if (!settings.useFingerprintCache) return null
        val commands = NodeCommands(project, app)
        val platformName = platform.name.lowercase()
        val line = if (settings.customFingerprint.isNotBlank()) {
            commands.shell(settings.customFingerprint, env = mapOf("TANDEM_PLATFORM" to platformName))
        } else {
            if (commands.resolve("node_modules/@expo/fingerprint") == null) return null
            commands.command(
                listOf(
                    commands.node, "-e",
                    "require('@expo/fingerprint').createProjectHashAsync(process.argv[1],{platforms:[process.argv[2]]})" +
                        ".then(h=>console.log(h)).catch(e=>{console.error(e);process.exit(1)})",
                    app.root.path, platformName,
                ),
            )
        }
        val result = Cli.run(line.getCommandLineList(null), timeout = 3.minutes, workDir = app.root, env = line.environment)
        if (!result.ok) {
            thisLogger().info("Fingerprint failed: ${result.stderr.take(500)}")
            return null
        }
        return result.stdout.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
    }

    fun lastBuilt(platform: DevicePlatform, deviceId: String): String? =
        read()[key(platform, deviceId)]?.jsonPrimitive?.content

    fun record(platform: DevicePlatform, deviceId: String, fingerprint: String) {
        val entries = read().toMutableMap()
        entries[key(platform, deviceId)] = JsonPrimitive(fingerprint)
        file.parentFile.mkdirs()
        file.writeText(JsonObject(entries).toString())
    }

    fun invalidate(platform: DevicePlatform, deviceId: String) {
        val entries = read().toMutableMap()
        if (entries.remove(key(platform, deviceId)) != null) file.writeText(JsonObject(entries).toString())
    }

    private fun key(platform: DevicePlatform, deviceId: String) = "${platform.name}:$deviceId"

    private fun read(): JsonObject =
        runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))
}
