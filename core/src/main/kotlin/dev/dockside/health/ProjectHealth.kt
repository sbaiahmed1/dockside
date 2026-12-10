package dev.dockside.health

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Checks of an Expo project that need no network: dependency versions against the ones the
 * installed Expo SDK expects (`expo/bundledNativeModules.json`, what `expo install` uses), and the
 * config plugins in app.json against what is installed.
 */
object ProjectHealth {
    enum class Kind { VERSION, PLUGIN_MISSING, PLUGIN_NOT_LISTED }

    data class Issue(val kind: Kind, val file: File, val key: String, val message: String, val expected: String? = null, val error: Boolean = false)

    /** [packageJson] and [appJson], when given, are read in place of the files (an editor's unsaved text). */
    fun check(root: File, packageJson: String? = null, appJson: String? = null): List<Issue> =
        versions(root, packageJson) + plugins(root, appJson, packageJson)

    private fun json(file: File): JsonObject? = runCatching { CdpClient.json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()

    private fun json(file: File, text: String?): JsonObject? =
        if (text == null) json(file) else runCatching { CdpClient.json.parseToJsonElement(text).jsonObject }.getOrNull()

    /** Dependencies whose range in package.json does not allow the version the Expo SDK expects. */
    fun versions(root: File, packageJson: String? = null): List<Issue> {
        val pkgFile = File(root, "package.json")
        val pkg = json(pkgFile, packageJson) ?: return emptyList()
        val expectedAll = json(File(root, "node_modules/expo/bundledNativeModules.json")) ?: return emptyList()
        val sdk = json(File(root, "node_modules/expo/package.json"))?.get("version")?.jsonPrimitive?.contentOrNull?.substringBefore('.')
        val out = mutableListOf<Issue>()
        for (section in listOf("dependencies", "devDependencies")) {
            val deps = pkg[section] as? JsonObject ?: continue
            for ((name, value) in deps) {
                val declared = (value as? JsonPrimitive)?.contentOrNull ?: continue
                val expected = (expectedAll[name] as? JsonPrimitive)?.contentOrNull ?: continue
                if (declared.startsWith("file:") || declared.startsWith("link:") || declared.startsWith("workspace:")) continue
                val base = Semver.minimum(expected) ?: continue
                val installed = json(File(root, "node_modules/$name/package.json"))?.get("version")?.jsonPrimitive?.contentOrNull
                val declaredOk = Semver.satisfies(base, declared) || (installed != null && Semver.satisfies(installed, declared) && Semver.satisfies(installed, expected))
                if (!declaredOk) {
                    out += Issue(Kind.VERSION, pkgFile, name,
                        "$name $declared does not match Expo SDK ${sdk ?: ""} (expects $expected)${installed?.let { "; $it is installed" }.orEmpty()}. Native code built for another version can crash or not build.",
                        expected = expected)
                } else if (installed != null && !Semver.satisfies(installed, expected)) {
                    out += Issue(Kind.VERSION, pkgFile, name, "$name $installed is installed, but Expo SDK ${sdk ?: ""} expects $expected: reinstall (npx expo install --fix).", expected = expected)
                }
            }
        }
        return out
    }

    /** app.json plugins that are not installed, and installed packages with a config plugin not listed. */
    fun plugins(root: File, appJson: String? = null, packageJson: String? = null): List<Issue> {
        val appFile = File(root, "app.json")
        val app = json(appFile, appJson) ?: return emptyList()
        val expo = app["expo"] as? JsonObject ?: app
        val listed = (expo["plugins"] as? JsonArray).orEmpty().mapNotNull { entry ->
            when (entry) {
                is JsonPrimitive -> entry.contentOrNull
                is JsonArray -> (entry.firstOrNull() as? JsonPrimitive)?.contentOrNull
                else -> null
            }
        }
        val out = mutableListOf<Issue>()
        for (plugin in listed) {
            val local = plugin.startsWith(".") || plugin.startsWith("/")
            val exists = if (local) listOf("", ".js", ".ts", ".cjs").any { File(root, plugin + it).exists() }
            else File(root, "node_modules/${plugin.substringBefore("/build").removeSuffix("/app.plugin")}").exists() || File(root, "node_modules/$plugin").exists()
            if (!exists) out += Issue(Kind.PLUGIN_MISSING, appFile, plugin, "Config plugin $plugin is not installed: prebuild fails. Install it (npx expo install $plugin) or remove it.", error = true)
        }
        val pkg = json(File(root, "package.json"), packageJson)
        val deps = (pkg?.get("dependencies") as? JsonObject)?.keys.orEmpty()
        for (dep in deps) {
            if (dep in listed || dep == "expo") continue
            val plugin = File(root, "node_modules/$dep/app.plugin.js")
            // Packages whose plugin has options people must set (permission texts) are listed by expo install.
            if (plugin.isFile && dep in PLUGIN_NEEDED) {
                out += Issue(Kind.PLUGIN_NOT_LISTED, appFile, dep, "$dep has a config plugin that is not in app.json \"plugins\": its native settings (permissions, entitlements) are not applied.")
            }
        }
        return out
    }

    /** Packages whose config plugin sets things the app needs (permission texts, entitlements). */
    private val PLUGIN_NEEDED = setOf(
        "expo-camera", "expo-location", "expo-media-library", "expo-image-picker", "expo-contacts", "expo-calendar",
        "expo-tracking-transparency", "expo-audio", "expo-av", "expo-local-authentication", "expo-sensors",
    )

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()

    /** Enough semver for npm ranges: exact, ~, ^, >=, <, x ranges and "||". */
    object Semver {
        private fun parts(v: String): List<Int>? {
            val core = v.trim().removePrefix("v").substringBefore('-').substringBefore('+')
            val nums = core.split('.').map { it.toIntOrNull() ?: if (it == "x" || it == "*") -1 else return null }
            return (nums + listOf(0, 0, 0)).take(3)
        }

        private fun compare(a: List<Int>, b: List<Int>): Int {
            for (i in 0..2) if (a[i] != b[i]) return a[i].compareTo(b[i])
            return 0
        }

        /** The lowest version a range allows ("~58.0.14" → "58.0.14"). */
        fun minimum(range: String): String? = Regex("""\d+(\.\d+){0,2}""").find(range)?.value

        fun satisfies(version: String, range: String): Boolean {
            val v = parts(version) ?: return false
            return range.split("||").any { alternative ->
                val r = alternative.trim()
                if (r.isEmpty() || r == "*" || r == "latest") return@any true
                r.split(Regex("\\s+")).all { part -> satisfiesOne(v, part) }
            }
        }

        private fun satisfiesOne(v: List<Int>, part: String): Boolean {
            val op = Regex("""^(\^|~|>=|<=|>|<|=)?""").find(part)!!.value
            val raw = part.removePrefix(op)
            val p = parts(raw) ?: return false
            val wildcard = p.indexOf(-1)
            val base = p.map { if (it < 0) 0 else it }
            fun cmp() = compare(v, base)
            return when (op) {
                ">=" -> cmp() >= 0
                ">" -> cmp() > 0
                "<=" -> cmp() <= 0
                "<" -> cmp() < 0
                "~" -> cmp() >= 0 && v[0] == base[0] && (raw.count { it == '.' } == 0 || v[1] == base[1])
                "^" -> cmp() >= 0 && when {
                    base[0] > 0 -> v[0] == base[0]
                    base[1] > 0 -> v[0] == 0 && v[1] == base[1]
                    else -> v[0] == 0 && v[1] == 0 && v[2] == base[2]
                }
                else -> when (wildcard) {
                    0 -> true
                    1 -> v[0] == base[0]
                    2 -> v[0] == base[0] && v[1] == base[1]
                    else -> cmp() == 0
                }
            }
        }
    }
}
