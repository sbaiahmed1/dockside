// Plugin versions for every module, declared once: `core`, `daemon` and `plugin` apply them without a version.
plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.intellij.platform") version "2.20.1" apply false
    id("com.google.protobuf") version "0.9.5" apply false
}

// The boundary between the IDE layer and `core` (docs/vscode/foundations/core-extraction.md).
// - `core` must never reference IntelliJ.
// - In `plugin`, only the files listed in plugin/intellij-imports.txt may reference IntelliJ. The list only
//   shrinks: a file that stops referencing IntelliJ must be taken off it, and a new file that needs IntelliJ
//   must be added on purpose.
val checkIntellijBoundary = tasks.register("checkIntellijBoundary") {
    group = "verification"
    description = "Fails when IntelliJ is referenced outside the files allowed to reference it."
    val coreSources = layout.projectDirectory.dir("core/src")
    val pluginSources = layout.projectDirectory.dir("plugin/src/main/kotlin")
    val allowList = layout.projectDirectory.file("plugin/intellij-imports.txt")
    inputs.files(fileTree(coreSources) { include("**/*.kt") }).withPropertyName("coreSources")
    inputs.files(fileTree(pluginSources) { include("**/*.kt") }).withPropertyName("pluginSources")
    inputs.file(allowList).withPropertyName("allowList")
    val marker = Regex("""\bcom\.intellij\.""")
    doLast {
        fun usesIntellij(file: File) = file.useLines { lines -> lines.any { marker.containsMatchIn(it) } }
        val errors = mutableListOf<String>()

        val coreDir = coreSources.asFile
        if (coreDir.isDirectory) {
            coreDir.walkTopDown().filter { it.isFile && it.extension == "kt" && usesIntellij(it) }.forEach {
                errors += "core must not reference IntelliJ: ${it.relativeTo(coreDir.parentFile.parentFile)}"
            }
        }

        val pluginDir = pluginSources.asFile
        val allowed = allowList.asFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
        val actual = pluginDir.walkTopDown().filter { it.isFile && it.extension == "kt" && usesIntellij(it) }
            .map { it.relativeTo(pluginDir).invariantSeparatorsPath }.toSet()
        (actual - allowed).sorted().forEach { errors += "not in plugin/intellij-imports.txt but references IntelliJ: $it" }
        (allowed - actual).sorted().forEach { errors += "in plugin/intellij-imports.txt but no longer references IntelliJ (remove it): $it" }

        if (errors.isNotEmpty()) throw GradleException(errors.joinToString("\n", prefix = "IntelliJ boundary:\n"))
    }
}
