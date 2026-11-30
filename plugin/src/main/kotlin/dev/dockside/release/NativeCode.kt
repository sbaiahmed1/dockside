package dev.dockside.release

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * The native code an app links, library by library (what CocoaPods installed, what autolinking
 * found, Expo modules, the app's own folders), and where in it given APIs are used. Store checks
 * look for the APIs that need a permission text or a privacy-manifest reason, as Apple and Google
 * do when a build is submitted.
 */
object NativeCode {
    data class Library(val name: String, val dir: File)

    data class Hit(val library: String, val file: File, val line: Int, val match: String)

    private val SKIPPED_DIRS = setOf("build", "node_modules", "test", "tests", "Tests", "androidTest", "__tests__", "example", "Example", "examples", "docs", ".gradle", "Pods")
    // Headers are left out: declaring a type there does not make the binary use it.
    private val IOS_SOURCES = setOf("m", "mm", "swift", "c", "cc", "cpp")
    private val ANDROID_SOURCES = setOf("java", "kt")

    private fun json(file: File): JsonObject? = runCatching { CdpClient.json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()

    /** The npm package a folder belongs to ("…/node_modules/@scope/name/ios" → "@scope/name"). */
    fun packageName(dir: File): String? {
        val parts = dir.invariantSeparatorsPath.split('/')
        val at = parts.lastIndexOf("node_modules")
        if (at < 0 || at + 1 >= parts.size) return null
        return if (parts[at + 1].startsWith("@") && at + 2 < parts.size) "${parts[at + 1]}/${parts[at + 2]}" else parts[at + 1]
    }

    /** iOS: the pods from Podfile.lock (with their folders), else autolinking and Expo modules; and the app's own code. */
    fun iosLibraries(root: File): List<Library> {
        val ios = File(root, "ios")
        val out = LinkedHashMap<String, Library>()
        fun add(name: String, dir: File) {
            if (!dir.isDirectory) return
            // React Native itself ships its own privacy manifest and is too large to scan on every check.
            if (packageName(dir) == "react-native") return
            if (dir.canonicalPath.startsWith(File(ios, "build").canonicalPath)) return
            out.putIfAbsent(dir.canonicalPath, Library(name, dir))
        }
        val lock = File(ios, "Podfile.lock")
        if (lock.isFile) {
            var inExternal = false
            var pod: String? = null
            val external = HashSet<String>()
            for (line in lock.readLines()) {
                if (!line.startsWith(" ")) inExternal = line.trim() == "EXTERNAL SOURCES:"
                if (!inExternal) continue
                Regex("""^ {2}(\S[^:]*):\s*$""").find(line)?.let { pod = it.groupValues[1].trim('"'); external += pod!! }
                Regex("""^ {4}:path:\s*"?([^"]+)"?\s*$""").find(line)?.let { m ->
                    val dir = File(ios, m.groupValues[1]).normalize()
                    add(packageName(dir) ?: pod ?: dir.name, if (File(dir, "ios").isDirectory) File(dir, "ios") else dir)
                }
            }
            // Pods from the CocoaPods repository, with their sources in ios/Pods (the folders of
            // pods installed from node_modules hold only their prebuilt frameworks).
            File(ios, "Pods").listFiles()?.filter { d ->
                d.isDirectory && d.name !in external && d.name !in setOf("Headers", "Local Podspecs", "Target Support Files", "Pods.xcodeproj") &&
                    !d.name.endsWith("-artifacts") && !d.name.endsWith("-prebuilt") && !d.name.startsWith("hermes-engine") && !d.name.startsWith("ReactNative")
            }?.forEach { add(it.name, it) }
        } else {
            autolinked(root, "ios").forEach { add(it.name, it.dir) }
            expoModules(root, "apple", "ios").forEach { add(it.name, it.dir) }
        }
        // The app's own native code.
        ios.listFiles()?.filter { it.isDirectory && File(it, "Info.plist").isFile && !it.name.endsWith("Tests") }?.forEach { add("(app)", it) }
        return out.values.toList()
    }

    /** Android: autolinked libraries, Expo modules, and the app's own code. */
    fun androidLibraries(root: File): List<Library> {
        val out = LinkedHashMap<String, Library>()
        fun add(lib: Library) { if (lib.dir.isDirectory) out.putIfAbsent(lib.dir.canonicalPath, lib) }
        autolinked(root, "android").forEach(::add)
        expoModules(root, "android", "android").forEach(::add)
        add(Library("(app)", File(root, "android/app/src/main")))
        return out.values.toList()
    }

    /** Libraries from React Native's autolinking output (written by the native build). */
    private fun autolinked(root: File, platform: String): List<Library> {
        val file = File(root, "$platform/build/generated/autolinking/autolinking.json")
        val deps = json(file)?.get("dependencies") as? JsonObject ?: return emptyList()
        return deps.mapNotNull { (name, value) ->
            val p = ((value as? JsonObject)?.get("platforms") as? JsonObject)?.get(platform) as? JsonObject ?: return@mapNotNull null
            val dir = (p["sourceDir"] as? JsonPrimitive)?.contentOrNull?.let(::File)
                ?: (p["podspecPath"] as? JsonPrimitive)?.contentOrNull?.let { File(it).parentFile }
                ?: return@mapNotNull null
            Library(name, dir)
        }
    }

    /** Expo modules installed in node_modules that support [platform] (Expo autolinks every one). */
    fun expoModules(root: File, vararg platform: String): List<Library> {
        val modules = File(root, "node_modules")
        val candidates = modules.listFiles().orEmpty().flatMap { d ->
            if (d.name.startsWith("@")) d.listFiles().orEmpty().toList() else listOf(d)
        } + File(modules, "expo/node_modules").listFiles().orEmpty()
        return candidates.mapNotNull { dir ->
            val config = json(File(dir, "expo-module.config.json")) ?: return@mapNotNull null
            val platforms = (config["platforms"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            if (platforms.none { it in platform }) return@mapNotNull null
            val folder = platform.map { File(dir, if (it == "apple") "ios" else it) }.firstOrNull { it.isDirectory } ?: return@mapNotNull null
            Library(packageName(dir) ?: dir.name, folder)
        }
    }

    /** The privacy manifests (*.xcprivacy) a library ships. */
    fun privacyManifests(lib: Library): List<File> =
        lib.dir.walkTopDown().onEnter { it == lib.dir || it.name !in SKIPPED_DIRS }.maxDepth(4).filter { it.isFile && it.extension == "xcprivacy" }.toList()

    /** The library manifest (android/src/main/AndroidManifest.xml). */
    fun androidManifest(lib: Library): File? =
        listOf(File(lib.dir, "src/main/AndroidManifest.xml"), File(lib.dir, "AndroidManifest.xml")).firstOrNull { it.isFile }

    /**
     * Where each pattern of [patterns] matches in [libraries]' sources ([ios] picks the file types):
     * the first match in each library, per pattern key.
     */
    fun find(libraries: List<Library>, patterns: Map<String, Regex>, ios: Boolean): Map<String, List<Hit>> {
        val extensions = if (ios) IOS_SOURCES else ANDROID_SOURCES
        val out = LinkedHashMap<String, MutableList<Hit>>()
        for (lib in libraries) {
            val found = HashSet<String>()
            lib.dir.walkTopDown().onEnter { it == lib.dir || it.name !in SKIPPED_DIRS }
                .filter { it.isFile && it.extension in extensions && it.length() < 2_000_000 }
                .forEach { file ->
                    if (found.size == patterns.size) return@forEach
                    val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                    for ((key, regex) in patterns) {
                        if (key in found) continue
                        val m = regex.findAll(text).firstOrNull { !inComment(text, it.range.first) } ?: continue
                        found += key
                        val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                        out.getOrPut(key) { mutableListOf() } += Hit(lib.name, file, line, m.value.trim())
                    }
                }
        }
        return out
    }

    /** Whether [offset] is in a // comment or a block comment's line (enough to skip notes). */
    private fun inComment(text: String, offset: Int): Boolean {
        val lineStart = text.lastIndexOf('\n', offset - 1) + 1
        val before = text.substring(lineStart, offset)
        return before.contains("//") || before.trimStart().startsWith("*") || before.trimStart().startsWith("/*")
    }
}
