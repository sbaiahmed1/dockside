package dev.dockside.project

import dev.dockside.ide.DocksideSettings
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

enum class ProjectKind { EXPO, REACT_NATIVE_CLI }

/** A React Native app on disk. */
data class RnProject(
    val root: File,
    val kind: ProjectKind,
    val reactNativeVersion: String?,
    val expoVersion: String?,
    val hasIosDir: Boolean,
    val hasAndroidDir: Boolean,
    /** A development build (expo-dev-client): its launcher picks the bundler, not the RN bundle location. */
    val devClient: Boolean = false,
) {
    val name: String get() = root.name
}

object RnProjectDetector {
    private val json = Json { ignoreUnknownKeys = true }

    /** Finds the app: the configured root, the project directory, or a direct/second-level child. */
    fun detect(project: Project): RnProject? {
        val base = project.guessProjectDir()?.path?.let(::File) ?: project.basePath?.let(::File) ?: return null
        val configured = DocksideSettings.getInstance(project).state.appRoot
        if (configured.isNotBlank()) {
            val dir = File(configured).let { if (it.isAbsolute) it else File(base, configured) }
            return inspect(dir)
        }
        return candidates(base).firstNotNullOfOrNull(::inspect)
    }

    fun candidates(base: File): Sequence<File> = sequence {
        yield(base)
        val skip = setOf("node_modules", ".git", "ios", "android", "build", ".idea")
        val children = base.listFiles { f -> f.isDirectory && f.name !in skip && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name }
        yieldAll(children)
        for (child in children) {
            yieldAll(child.listFiles { f -> f.isDirectory && f.name !in skip && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name })
        }
    }

    fun inspect(dir: File): RnProject? {
        val packageJson = File(dir, "package.json").takeIf { it.isFile } ?: return null
        val pkg = runCatching { json.parseToJsonElement(packageJson.readText()).jsonObject }.getOrNull() ?: return null
        val deps = listOf("dependencies", "devDependencies").mapNotNull { pkg[it] as? JsonObject }
        fun version(name: String) = deps.firstNotNullOfOrNull { it[name]?.jsonPrimitive?.content }
        val rn = version("react-native") ?: return null
        val expo = version("expo")
        return RnProject(
            root = dir,
            kind = if (expo != null) ProjectKind.EXPO else ProjectKind.REACT_NATIVE_CLI,
            reactNativeVersion = rn,
            expoVersion = expo,
            hasIosDir = File(dir, "ios").isDirectory,
            hasAndroidDir = File(dir, "android").isDirectory,
            devClient = version("expo-dev-client") != null,
        )
    }
}
