package dev.dockside.release

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * The files of a React Native project that decide what is submitted to the stores: Info.plist and
 * the Xcode project's build settings, the Android manifest and Gradle files, app.json and eas.json.
 * Each is read once, when first asked for.
 */
class AppFiles(val root: File) {
    private fun json(file: File): JsonObject? = runCatching { CdpClient.json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()

    val packageJson: JsonObject? by lazy { json(File(root, "package.json")) }
    val appJsonFile = File(root, "app.json")
    /** app.json's "expo" object (or the whole file for bare apps). */
    val expo: JsonObject? by lazy { json(appJsonFile)?.let { it["expo"] as? JsonObject ?: it } }
    val easJson: JsonObject? by lazy { json(File(root, "eas.json")) }
    val isExpo: Boolean get() = packageJson?.let { (it["dependencies"] as? JsonObject)?.containsKey("expo") } == true

    /* iOS ----------------------------------------------------------------------------------- */

    val iosDir = File(root, "ios")
    val hasIos: Boolean get() = iosDir.isDirectory && pbxproj != null

    val pbxproj: File? by lazy {
        iosDir.listFiles { f -> f.name.endsWith(".xcodeproj") && !f.name.startsWith("Pods") }?.map { File(it, "project.pbxproj") }?.firstOrNull { it.isFile }
    }

    /** The app target's Release build settings (the configuration that is archived for the store). */
    val buildSettings: Map<String, String> by lazy { pbxproj?.let { appBuildSettings(it.readText()) }.orEmpty() }

    /** The app target's folder (holding Info.plist). */
    val iosTarget: File? by lazy {
        buildSettings["INFOPLIST_FILE"]?.let { File(iosDir, it).parentFile }?.takeIf { it.isDirectory }
            ?: iosDir.listFiles()?.firstOrNull { it.isDirectory && File(it, "Info.plist").isFile && !it.name.endsWith("Tests") }
    }

    val infoPlistFile: File? by lazy {
        buildSettings["INFOPLIST_FILE"]?.let { File(iosDir, it) }?.takeIf { it.isFile } ?: iosTarget?.let { File(it, "Info.plist") }?.takeIf { it.isFile }
    }
    val infoPlist: Map<String, Any?> by lazy { infoPlistFile?.let(Plist::read).orEmpty() }

    /** A value of Info.plist with $(SETTING) references replaced by the build settings. */
    fun plistString(key: String): String? = (infoPlist[key] as? String)?.let(::resolve)

    fun resolve(value: String): String = Regex("""\$[({]([A-Za-z0-9_]+)(:[^)}]*)?[)}]""").replace(value) { m ->
        buildSettings[m.groupValues[1]] ?: when (m.groupValues[1]) {
            "PRODUCT_NAME", "TARGET_NAME" -> buildSettings["PRODUCT_NAME"] ?: iosTarget?.name.orEmpty()
            else -> m.value
        }
    }

    val privacyManifestFile: File? by lazy {
        iosTarget?.let { t -> t.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.extension == "xcprivacy" } }
    }

    /* Android -------------------------------------------------------------------------------- */

    val androidDir = File(root, "android")
    val manifestFile = File(androidDir, "app/src/main/AndroidManifest.xml")
    val debugManifestFile = File(androidDir, "app/src/debug/AndroidManifest.xml")
    val hasAndroid: Boolean get() = manifestFile.isFile
    val manifest: String by lazy { manifestFile.takeIf { it.isFile }?.readText().orEmpty() }
    val debugManifest: String by lazy { debugManifestFile.takeIf { it.isFile }?.readText().orEmpty() }

    val gradleFile: File? by lazy { listOf("app/build.gradle", "app/build.gradle.kts").map { File(androidDir, it) }.firstOrNull { it.isFile } }
    val gradle: String by lazy { gradleFile?.readText().orEmpty() }
    val gradleProperties: Map<String, String> by lazy {
        File(androidDir, "gradle.properties").takeIf { it.isFile }?.readLines().orEmpty()
            .filter { '=' in it && !it.trimStart().startsWith("#") }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
    }

    /** A Gradle setting in defaultConfig ("versionCode 3", "versionCode = 3"), as written. */
    fun gradleValue(name: String): String? =
        Regex("""(?m)^\s*$name\s*=?\s*(?:\(\s*)?["']?([^"'\s)]+)["']?""").find(gradle)?.groupValues?.get(1)

    /** The SDK level the app targets, and where it comes from. */
    fun androidSdk(kind: String): Pair<Int, String>? {
        val name = "${kind}SdkVersion"
        gradleValue(name)?.toIntOrNull()?.let { return it to "android/app/build.gradle" }
        gradleValue("${kind}Sdk")?.toIntOrNull()?.let { return it to "android/app/build.gradle" }
        val topGradle = File(androidDir, "build.gradle").takeIf { it.isFile }?.readText().orEmpty()
        Regex("""$name\s*=\s*(\d+)""").find(topGradle)?.let { return it.groupValues[1].toInt() to "android/build.gradle" }
        gradleProperties["android.$name"]?.toIntOrNull()?.let { return it to "android/gradle.properties" }
        // React Native's default, from its version catalog.
        val catalog = File(root, "node_modules/react-native/gradle/libs.versions.toml").takeIf { it.isFile }?.readText().orEmpty()
        Regex("""(?m)^$kind[Ss]dk\s*=\s*"(\d+)"""").find(catalog)?.let { return it.groupValues[1].toInt() to "React Native's default" }
        return null
    }

    data class Permission(val name: String, val maxSdk: Int?, val removed: Boolean, val line: Int)

    /** The <uses-permission> elements of a manifest. */
    fun permissions(manifestText: String): List<Permission> {
        val lines = manifestText.split('\n')
        return Regex("""<uses-permission(?:-sdk-23)?\b[^>]*>""").findAll(manifestText).mapNotNull { m ->
            val tag = m.value
            val name = Regex("""android:name\s*=\s*"([^"]+)"""").find(tag)?.groupValues?.get(1) ?: return@mapNotNull null
            val line = manifestText.substring(0, m.range.first).count { it == '\n' } + 1
            Permission(
                name,
                Regex("""android:maxSdkVersion\s*=\s*"(\d+)"""").find(tag)?.groupValues?.get(1)?.toIntOrNull(),
                Regex("""tools:node\s*=\s*"remove"""").containsMatchIn(tag),
                line.coerceAtMost(lines.size),
            )
        }.toList()
    }

    /** An attribute of the <application> element. */
    fun applicationAttribute(manifestText: String, name: String): String? {
        val app = Regex("""<application\b[^>]*>""").find(manifestText)?.value ?: return null
        return Regex("""android:$name\s*=\s*"([^"]*)"""").find(app)?.groupValues?.get(1)
    }

    fun lineInManifest(text: String): Int = Finding.lineOf(manifestFile, text)

    /* Shared ---------------------------------------------------------------------------------- */

    fun expoString(vararg path: String): String? {
        var node: JsonElement? = expo
        for (p in path) node = (node as? JsonObject)?.get(p) ?: return null
        return (node as? JsonPrimitive)?.contentOrNull
    }

    companion object {
        /**
         * The Release build settings of the app target in a project.pbxproj: the configuration
         * with an Info.plist that is not a test bundle's.
         */
        fun appBuildSettings(pbx: String, configuration: String = "Release"): Map<String, String> {
            val blocks = Regex("""isa = XCBuildConfiguration;[^{]*?buildSettings = \{(.*?)\n\s*\};\s*name = "?([^";]+)"?;""", RegexOption.DOT_MATCHES_ALL).findAll(pbx)
                .map { it.groupValues[2] to settings(it.groupValues[1]) }
                .filter { (_, s) -> s["INFOPLIST_FILE"] != null && s["TEST_HOST"] == null && s["BUNDLE_LOADER"] == null && !(s["PRODUCT_BUNDLE_IDENTIFIER"] ?: "").endsWith("Tests") }
                .toList()
            return (blocks.firstOrNull { it.first == configuration } ?: blocks.firstOrNull())?.second.orEmpty()
        }

        private fun settings(body: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            Regex("""(?m)^\s*"?([A-Za-z0-9_\[\]=*. -]+?)"?\s*=\s*(\(.*?\)|"(?:[^"\\]|\\.)*"|[^;]*);""", RegexOption.DOT_MATCHES_ALL).findAll(body).forEach { m ->
                out[m.groupValues[1].trim()] = m.groupValues[2].trim().removeSurrounding("\"")
            }
            return out
        }
    }
}
