package dev.dockside.health

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * How ready a React Native app is for the New Architecture (Fabric, TurboModules, bridgeless):
 * what the project asks for, which of its libraries with native code support it, and the
 * old-architecture APIs its own code uses. Everything is read from the project; nothing is sent anywhere.
 */
object NewArchitecture {
    enum class Support(val label: String, val ok: Boolean) {
        EXPO_MODULE("Expo module (works with both architectures)", true),
        CODEGEN("New Architecture module (codegen)", true),
        NITRO("Nitro module (works with the New Architecture)", true),
        INTEROP_ONLY("Old-architecture module: runs only through the interop layer", false),
    }

    data class Library(val name: String, val version: String?, val support: Support)

    data class Setting(val where: String, val value: Boolean?)

    data class Config(val reactNative: String?, val settings: List<Setting>) {
        /** React Native 0.82 removed the old architecture: the New Architecture is always on. */
        val alwaysOn: Boolean get() = reactNative?.let { ProjectHealth.Semver.satisfies(it, ">=0.82.0") } == true
        val disabledSomewhere: List<Setting> get() = if (alwaysOn) emptyList() else settings.filter { it.value == false }
    }

    data class LegacyUse(val file: File, val line: Int, val column: Int, val api: String, val message: String)

    data class Pattern(val regex: Regex, val api: (MatchResult) -> String, val message: String)

    val PATTERNS = listOf(
        Pattern(Regex("""\bNativeModules\.(\w+)"""), { "NativeModules.${it.groupValues[1]}" },
            "NativeModules is the old architecture's module registry: with the New Architecture it works only through the interop layer. Use TurboModuleRegistry.getEnforcing (or the module's package)."),
        Pattern(Regex("""\brequireNativeComponent\s*\("""), { "requireNativeComponent" },
            "requireNativeComponent creates an old-architecture view: use codegenNativeComponent with a typed spec (Fabric)."),
        Pattern(Regex("""\bUIManager\.(dispatchViewManagerCommand|getViewManagerConfig|hasViewManagerConfig|measure|measureInWindow|measureLayout|setLayoutAnimationEnabledExperimental)\b"""), { "UIManager.${it.groupValues[1]}" },
            "UIManager's view-manager API is the old architecture's: use the component's ref (ref.measure…) or codegenNativeCommands."),
        Pattern(Regex("""\bfindNodeHandle\s*\("""), { "findNodeHandle" },
            "findNodeHandle does not exist with Fabric's components (it returns null): pass the ref itself."),
        Pattern(Regex("""\.setNativeProps\s*\("""), { "setNativeProps" },
            "setNativeProps is only partly supported by Fabric: update state, or animate with Reanimated."),
    )

    private fun json(file: File): JsonObject? = runCatching { CdpClient.json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    fun config(root: File): Config {
        val rn = json(File(root, "node_modules/react-native/package.json"))?.str("version")
        val settings = mutableListOf<Setting>()
        File(root, "android/gradle.properties").takeIf { it.isFile }?.readLines()
            ?.firstOrNull { it.trim().startsWith("newArchEnabled") }
            ?.let { settings += Setting("android/gradle.properties", it.substringAfter('=').trim().toBooleanStrictOrNull()) }
        json(File(root, "ios/Podfile.properties.json"))?.str("newArchEnabled")
            ?.let { settings += Setting("ios/Podfile.properties.json", it.toBooleanStrictOrNull()) }
        json(File(root, "app.json"))?.let { app -> (app["expo"] as? JsonObject ?: app).str("newArchEnabled") }
            ?.let { settings += Setting("app.json (expo.newArchEnabled)", it.toBooleanStrictOrNull()) }
        return Config(rn, settings)
    }

    /** The dependencies with native code, and how they support the New Architecture. */
    fun libraries(root: File): List<Library> {
        val pkg = json(File(root, "package.json")) ?: return emptyList()
        val names = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
        return names.sorted().mapNotNull { name ->
            val dir = File(root, "node_modules/$name")
            val meta = json(File(dir, "package.json")) ?: return@mapNotNull null
            val native = File(dir, "ios").isDirectory || File(dir, "android").isDirectory || dir.listFiles()?.any { it.name.endsWith(".podspec") } == true
            if (!native) return@mapNotNull null
            val support = when {
                File(dir, "expo-module.config.json").isFile -> Support.EXPO_MODULE
                meta.containsKey("codegenConfig") -> Support.CODEGEN
                File(dir, "nitro.json").isFile -> Support.NITRO
                else -> Support.INTEROP_ONLY
            }
            Library(name, meta.str("version"), support)
        }
    }

    private val SOURCE = setOf("js", "jsx", "ts", "tsx")
    private val SKIPPED = setOf("node_modules", "ios", "android", ".expo", ".git", "build", "dist", ".dockside")

    /** Old-architecture APIs in the app's own JavaScript and TypeScript. */
    fun legacyUses(root: File): List<LegacyUse> {
        val out = mutableListOf<LegacyUse>()
        root.walkTopDown().onEnter { it == root || it.name !in SKIPPED }.filter { it.isFile && it.extension in SOURCE && !it.name.endsWith(".d.ts") }.forEach { file ->
            out += scan(file, file.readText())
        }
        return out
    }

    fun scan(file: File, text: String): List<LegacyUse> {
        val lineStarts = mutableListOf(0).apply { text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
        return PATTERNS.flatMap { p ->
            p.regex.findAll(text).filter { !inComment(text, it.range.first) }.map { m ->
                val line = lineStarts.indexOfLast { it <= m.range.first }
                LegacyUse(file, line + 1, m.range.first - lineStarts[line], p.api(m), p.message)
            }.toList()
        }.sortedWith(compareBy({ it.line }, { it.column }))
    }

    /** Whether [offset] is in a // comment (enough to skip commented-out code). */
    private fun inComment(text: String, offset: Int): Boolean {
        val lineStart = text.lastIndexOf('\n', offset - 1) + 1
        return text.substring(lineStart, offset).contains("//")
    }
}
