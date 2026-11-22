package dev.tandem.project

import com.intellij.openapi.project.Project
import dev.tandem.device.DevicePlatform
import dev.tandem.util.Cli
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.time.Duration.Companion.minutes

/** The app's identifiers: iOS bundle id, Android package, URL scheme. */
data class AppIdentity(val iosBundleId: String?, val androidPackage: String?, val scheme: String?) {
    fun idFor(platform: DevicePlatform): String? = if (platform == DevicePlatform.IOS) iosBundleId else androidPackage
}

object AppIdentityResolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun resolve(project: Project, app: RnProject): AppIdentity {
        val fromNative = AppIdentity(
            iosBundleId = iosBundleIdFromProject(app.root),
            androidPackage = androidPackageFromGradle(app.root),
            scheme = null,
        )
        if (app.kind != ProjectKind.EXPO) return fromNative
        val expo = expoConfig(project, app) ?: return fromNative
        return AppIdentity(
            iosBundleId = expo.iosBundleId ?: fromNative.iosBundleId,
            androidPackage = expo.androidPackage ?: fromNative.androidPackage,
            scheme = expo.scheme,
        )
    }

    private suspend fun expoConfig(project: Project, app: RnProject): AppIdentity? {
        val commands = NodeCommands(project, app)
        val line = runCatching { commands.script(commands.expoCli, "config", "--json", "--type", "public", env = mapOf("CI" to "1")) }.getOrNull() ?: return null
        val result = Cli.run(line.getCommandLineList(null), timeout = 2.minutes, workDir = app.root, env = line.environment)
        if (!result.ok) return null
        return parseExpoConfig(result.stdout)
    }

    fun parseExpoConfig(text: String): AppIdentity? {
        val start = text.indexOf('{').takeIf { it >= 0 } ?: return null
        val root = runCatching { json.parseToJsonElement(text.substring(start)).jsonObject }.getOrNull() ?: return null
        val config = root["exp"]?.jsonObject ?: root
        return AppIdentity(
            iosBundleId = config["ios"]?.jsonObject?.get("bundleIdentifier")?.jsonPrimitive?.content,
            androidPackage = config["android"]?.jsonObject?.get("package")?.jsonPrimitive?.content,
            scheme = config["scheme"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() },
        )
    }

    fun iosBundleIdFromProject(root: File): String? {
        val pbx = File(root, "ios").listFiles { f -> f.name.endsWith(".xcodeproj") }
            ?.map { File(it, "project.pbxproj") }?.firstOrNull { it.isFile } ?: return null
        return parseBundleId(pbx.readText())
    }

    fun parseBundleId(pbxproj: String): String? =
        Regex("""PRODUCT_BUNDLE_IDENTIFIER = "?([^";]+)"?;""").findAll(pbxproj)
            .map { it.groupValues[1] }
            .firstOrNull { !it.contains("$(") && !it.endsWith("Tests") }

    fun androidPackageFromGradle(root: File): String? {
        val gradle = listOf("android/app/build.gradle", "android/app/build.gradle.kts").map { File(root, it) }.firstOrNull { it.isFile } ?: return null
        return parseApplicationId(gradle.readText())
    }

    fun parseApplicationId(gradle: String): String? =
        Regex("""applicationId\s*=?\s*["']([^"']+)["']""").find(gradle)?.groupValues?.get(1)
            ?: Regex("""namespace\s*=?\s*["']([^"']+)["']""").find(gradle)?.groupValues?.get(1)
}
