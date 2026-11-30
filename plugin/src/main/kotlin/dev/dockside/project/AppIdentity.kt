package dev.dockside.project

import com.intellij.openapi.project.Project
import dev.dockside.device.DevicePlatform
import dev.dockside.util.Cli
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.time.Duration.Companion.minutes

/** The app's identifiers: iOS bundle id, Android package, URL scheme. */
data class AppIdentity(val iosBundleId: String?, val androidPackage: String?, val scheme: String?, val slug: String? = null) {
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
            androidPackage = expo.androidPackage?.let { withGradleSuffix(it, app.root) } ?: fromNative.androidPackage,
            scheme = expo.scheme,
            slug = expo.slug,
        )
    }

    /**
     * [expoPackage] with the `applicationIdSuffix` the generated build.gradle adds to it (a config
     * plugin can add one per flavour, which `expo config` does not show).
     */
    private fun withGradleSuffix(expoPackage: String, root: File): String {
        val gradle = gradleFile(root)?.readText() ?: return expoPackage
        val id = Regex("""applicationId\s*=?\s*["']([^"']+)["']""").find(gradle)?.groupValues?.get(1)
        return if (id == expoPackage) expoPackage + parseApplicationIdSuffix(gradle).orEmpty() else expoPackage
    }

    private fun gradleFile(root: File) = listOf("android/app/build.gradle", "android/app/build.gradle.kts").map { File(root, it) }.firstOrNull { it.isFile }

    private suspend fun expoConfig(project: Project, app: RnProject): AppIdentity? {
        val commands = NodeCommands(project, app)
        val line = runCatching { commands.script(commands.expoCli, "config", "--json", "--type", "public", env = mapOf("CI" to "1") + FlavorService.getInstance(project).env()) }.getOrNull() ?: return null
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
            // `scheme` may be a list: the first is the app's own.
            scheme = config["scheme"]?.let { s ->
                runCatching { s.jsonPrimitive.content }.getOrNull() ?: runCatching { s.jsonArray.first().jsonPrimitive.content }.getOrNull()
            },
            slug = config["slug"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() },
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

    /** The generated app's ID when its defaultConfig adds an `applicationIdSuffix`, else null. */
    fun androidSuffixedId(root: File): String? {
        val gradle = gradleFile(root)?.readText() ?: return null
        if (parseApplicationIdSuffix(gradle).isNullOrEmpty()) return null
        return parseApplicationId(gradle)
    }

    fun androidPackageFromGradle(root: File): String? = gradleFile(root)?.let { parseApplicationId(it.readText()) }

    /** The installed package: `applicationId` (else the namespace) plus `applicationIdSuffix` of the default config. */
    fun parseApplicationId(gradle: String): String? {
        val id = Regex("""applicationId\s*=?\s*["']([^"']+)["']""").find(gradle)?.groupValues?.get(1)
            ?: Regex("""namespace\s*=?\s*["']([^"']+)["']""").find(gradle)?.groupValues?.get(1)
            ?: return null
        return id + parseApplicationIdSuffix(gradle).orEmpty()
    }

    /** `applicationIdSuffix` set in defaultConfig (not a build type's, which `debug`/`release` add only to their builds). */
    fun parseApplicationIdSuffix(gradle: String): String? {
        val start = Regex("""defaultConfig\s*\{""").find(gradle) ?: return null
        var depth = 1
        var i = start.range.last + 1
        while (i < gradle.length && depth > 0) {
            when (gradle[i]) { '{' -> depth++; '}' -> depth-- }
            i++
        }
        return Regex("""applicationIdSuffix\s*=?\s*["']([^"']*)["']""").find(gradle.substring(start.range.last, i))?.groupValues?.get(1)
    }
}
