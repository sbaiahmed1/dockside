package dev.dockside.project

import dev.dockside.ide.DocksideSettings
import com.intellij.openapi.project.Project
import dev.dockside.core.host.Dockside
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DevicePlatform
import dev.dockside.util.Cli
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
        File(Dockside.host.systemDir, "dockside/builds/$key.json")
    }

    /** The current native fingerprint, or null when it cannot be computed (always rebuild then). */
    suspend fun fingerprint(platform: DevicePlatform): String? {
        val settings = DocksideSettings.getInstance(project).state
        if (!settings.useFingerprintCache) return null
        val commands = NodeCommands(project, app)
        val platformName = platform.name.lowercase()
        val line = if (settings.customFingerprint.isNotBlank()) {
            commands.shell(settings.customFingerprint, env = mapOf("DOCKSIDE_PLATFORM" to platformName) + flavorEnv())
        } else {
            if (commands.resolve("node_modules/@expo/fingerprint") == null) return null
            commands.command(
                listOf(
                    commands.node, "-e",
                    // Version numbers do not change native code; some configs make them from the clock (a
                    // build number per minute), which would rebuild on every run. Added to the project's own skips.
                    "const f=require('@expo/fingerprint'),p=require('path');let o={platforms:[process.argv[2]]};" +
                        "if(f.SourceSkips&&f.SourceSkips.ExpoConfigVersions){let c;try{c=require(p.join(process.argv[1],'fingerprint.config.js')).sourceSkips}catch(e){}" +
                        "o.sourceSkips=(c??f.DEFAULT_SOURCE_SKIPS??0)|f.SourceSkips.ExpoConfigVersions}" +
                        "f.createProjectHashAsync(process.argv[1],o).then(h=>console.log(h)).catch(e=>{console.error(e);process.exit(1)})",
                    app.root.path, platformName,
                ),
                // The app config is evaluated for the fingerprint: with the flavour's variables.
                env = flavorEnv(),
            )
        }
        val result = Cli.run(line.getCommandLineList(null), timeout = 3.minutes, workDir = app.root, env = line.environment)
        if (!result.ok) {
            docksideLog().info("Fingerprint failed: ${result.stderr.take(500)}")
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

    private fun flavorEnv() = FlavorService.getInstance(project).env()

    /** One entry per device and flavour: each flavour is a separate app with its own build. */
    private fun key(platform: DevicePlatform, deviceId: String) =
        "${platform.name}:$deviceId" + (FlavorService.getInstance(project).current()?.let { ":${it.name}" } ?: "")

    /** The flavour the native folder of [platform] was last generated for ("" = none), null when unknown. */
    fun prebuiltFlavor(platform: DevicePlatform): String? = read()["prebuild:${platform.name}"]?.jsonPrimitive?.content

    fun recordPrebuild(platform: DevicePlatform, flavor: String) {
        val entries = read().toMutableMap()
        entries["prebuild:${platform.name}"] = JsonPrimitive(flavor)
        file.parentFile.mkdirs()
        file.writeText(JsonObject(entries).toString())
    }

    private fun read(): JsonObject =
        runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))
}
