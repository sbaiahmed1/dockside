package dev.dockside.health

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Upgrades of Expo and React Native: the versions available, what changes in package.json (the
 * versions the target Expo SDK expects for each package the app uses), and for apps whose native
 * folders are maintained by hand, React Native's template diff between the two versions.
 */
object UpgradeAssistant {
    data class Change(val name: String, val from: String, val to: String)

    data class Plan(
        val target: String,
        val changes: List<Change>,
        /** Where to read about the release. */
        val notes: String,
        /** React Native's template changes (native files), for ios/android maintained by hand; null otherwise. */
        val nativeDiff: String?,
        val nativeDiffUrl: String?,
    )

    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).build()

    var registry = "https://registry.npmjs.org"
    var unpkg = "https://unpkg.com"
    var rnDiff = "https://raw.githubusercontent.com/react-native-community/rn-diff-purge/diffs/diffs"

    private fun get(url: String): String? = runCatching {
        val response = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString())
        response.body().takeIf { response.statusCode() == 200 }
    }.getOrNull()

    private fun json(text: String?): JsonObject? = text?.let { runCatching { CdpClient.json.parseToJsonElement(it).jsonObject }.getOrNull() }

    /** A version to upgrade to: the newest release of one series (an Expo SDK, a React Native 0.NN). */
    data class Target(
        val version: String,
        /** "55" for Expo SDK 55, "0.83" for React Native 0.83. */
        val series: String,
        /** The next series after the current one (or the current one's newest patch): Expo upgrades one SDK at a time. */
        val recommended: Boolean,
        val latest: Boolean,
        /** For Expo: the React Native version that SDK uses. */
        val reactNative: String? = null,
    )

    /**
     * Every newer Expo SDK, each at its newest patch, and the current SDK's newest patch when newer.
     * Read from npm's list of versions (dist-tags name only some SDKs); dist-tags when that fails.
     */
    fun expoTargets(current: String): List<Target> =
        targets("expo", current) { it.major.toString() }
            ?: fromDistTags(current)

    /** Every newer React Native 0.NN, each at its newest patch, for apps without Expo. */
    fun reactNativeTargets(current: String): List<Target> =
        targets("react-native", current) { "${it.major}.${it.minor}" } ?: emptyList()

    /** The React Native version an Expo SDK release uses. */
    fun reactNativeForExpo(version: String): String? =
        (json(get("$unpkg/expo@$version/bundledNativeModules.json"))?.get("react-native") as? JsonPrimitive)?.contentOrNull

    data class Release(val major: Int, val minor: Int, val patch: Int) : Comparable<Release> {
        override fun compareTo(other: Release) = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
        override fun toString() = "$major.$minor.$patch"

        companion object {
            fun parse(v: String): Release? = Regex("""^[~^=v]*(\d+)\.(\d+)\.(\d+)$""").find(v.trim())?.destructured?.let { (a, b, c) -> Release(a.toInt(), b.toInt(), c.toInt()) }
        }
    }

    /** From [versions] (npm's, with whether each is deprecated): the newest stable release of each newer series. */
    fun newerReleases(versions: Map<String, Boolean>, current: String, series: (Release) -> String): List<Target> {
        val now = Release.parse(current) ?: return emptyList()
        val nowSeries = series(now)
        val newest = versions.filterValues { deprecated -> !deprecated }.keys.mapNotNull(Release::parse)
            .groupBy(series).mapValues { (_, list) -> list.max() }
        val newer = newest.values.filter { it > now }.sorted()
        if (newer.isEmpty()) return emptyList()
        // Recommended: the next series; the current series' patch only when it is all there is.
        val next = newer.firstOrNull { series(it) != nowSeries } ?: newer.first()
        return newer.map { r -> Target(r.toString(), series(r), recommended = r == next, latest = r == newer.last()) }
    }

    private fun targets(pkg: String, current: String, series: (Release) -> String): List<Target>? {
        // The abbreviated document: versions without their readmes (about 2 MB for expo).
        val text = runCatching {
            val request = HttpRequest.newBuilder(URI("$registry/$pkg")).timeout(Duration.ofSeconds(60))
                .header("Accept", "application/vnd.npm.install-v1+json").GET().build()
            http.send(request, HttpResponse.BodyHandlers.ofString()).takeIf { it.statusCode() == 200 }?.body()
        }.getOrNull()
        val versions = (json(text)?.get("versions") as? JsonObject) ?: return null
        return newerReleases(versions.mapValues { (_, v) -> (v as? JsonObject)?.get("deprecated") != null }, current, series)
    }

    private fun fromDistTags(current: String): List<Target> {
        val tags = json(get("$registry/-/package/expo/dist-tags")) ?: return emptyList()
        val versions = tags.entries.mapNotNull { (tag, v) ->
            val version = (v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if ((tag == "latest" || tag.matches(Regex("sdk-\\d+"))) && !version.contains('-')) version else null
        }
        return newerReleases(versions.associateWith { false }, current) { it.major.toString() }
    }

    /** What upgrading the app in [root] to Expo [target] changes. */
    fun expoPlan(root: File, target: String): Plan? {
        val pkg = json(File(root, "package.json").takeIf { it.isFile }?.readText()) ?: return null
        val expected = json(get("$unpkg/expo@$target/bundledNativeModules.json")) ?: return null
        val changes = mutableListOf<Change>()
        for (section in listOf("dependencies", "devDependencies")) {
            val deps = pkg[section] as? JsonObject ?: continue
            for ((name, value) in deps) {
                val declared = (value as? JsonPrimitive)?.contentOrNull ?: continue
                val to = if (name == "expo") "~$target" else (expected[name] as? JsonPrimitive)?.contentOrNull ?: continue
                if (declared != to) changes += Change(name, declared, to)
            }
        }
        val fromRn = (pkg["dependencies"] as? JsonObject)?.get("react-native")?.let { (it as? JsonPrimitive)?.contentOrNull }
        val toRn = (expected["react-native"] as? JsonPrimitive)?.contentOrNull
        val native = nativeDiffFor(root, fromRn, toRn)
        return Plan(target, changes, "https://expo.dev/changelog/sdk-${target.substringBefore('.')}", native?.second, native?.first)
    }

    /** Upgrading a React Native app without Expo to [target]. */
    fun reactNativePlan(root: File, target: String): Plan? {
        val pkg = json(File(root, "package.json").takeIf { it.isFile }?.readText()) ?: return null
        val from = (pkg["dependencies"] as? JsonObject)?.get("react-native")?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return null
        val native = nativeDiffFor(root, from, target, always = true)
        return Plan(target, listOf(Change("react-native", from, target)), "https://react-native-community.github.io/upgrade-helper/?from=${clean(from)}&to=$target", native?.second, native?.first)
    }

    private fun clean(v: String) = v.trimStart('~', '^', '=', 'v')

    /**
     * React Native's template diff [from] → [to] (rn-diff-purge), when the native folders are kept
     * by hand (not generated by expo prebuild) or [always].
     */
    private fun nativeDiffFor(root: File, from: String?, to: String?, always: Boolean = false): Pair<String, String>? {
        if (from == null || to == null || clean(from) == clean(to)) return null
        val generated = listOf("ios", "android").all { dir ->
            !File(root, dir).isDirectory || File(root, ".gitignore").takeIf { it.isFile }?.readLines()?.any { it.trim().trimEnd('/').trimStart('/') == dir } == true
        }
        if (generated && !always) return null
        val url = "$rnDiff/${clean(from)}..${clean(to)}.diff"
        return get(url)?.let { url to it }
    }

    /** package.json with the plan's versions (only the version strings change, the rest stays as written). */
    fun applied(packageJson: String, plan: Plan): String {
        var text = packageJson
        for (c in plan.changes) {
            text = text.replace(Regex("(\"${Regex.escape(c.name)}\"\\s*:\\s*\")${Regex.escape(c.from)}(\")"), "$1${c.to}$2")
        }
        return text
    }
}
