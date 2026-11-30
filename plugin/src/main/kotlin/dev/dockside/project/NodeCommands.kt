package dev.dockside.project

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.util.EnvironmentUtil
import java.io.File

/** Builds command lines that run the project's own CLIs with the project's Node interpreter. */
class NodeCommands(private val project: Project, private val app: RnProject) {
    val node: String by lazy {
        configuredInterpreter()?.takeIf { File(it).canExecute() }
            ?: findOnPath("node")
            ?: "node"
    }

    private fun findOnPath(name: String): String? =
        (EnvironmentUtil.getValue("PATH") ?: System.getenv("PATH")).orEmpty()
            .split(File.pathSeparatorChar)
            .map { File(it, name) }
            .firstOrNull { it.canExecute() }?.path

    /**
     * The Node interpreter configured in Settings | Languages & Frameworks | Node.js. Read
     * reflectively: the accessor is not part of the published API surface.
     */
    private fun configuredInterpreter(): String? = runCatching {
        val manager = Class.forName(
            "com.intellij.javascript.nodejs.interpreter.NodeJsInterpreterManager", true, javaClass.classLoader,
        ).getMethod("getInstance", Project::class.java).invoke(null, project)
        manager.javaClass.getMethod("getInterpreterSystemDependentPath").invoke(manager) as String?
    }.getOrNull()

    /** `node <script> args...` in the app root, with the interpreter's directory first on PATH. */
    fun script(script: String, vararg args: String, env: Map<String, String> = emptyMap()): GeneralCommandLine {
        val path = resolve(script)?.path ?: throw IllegalStateException("$script not found. Run your package manager's install first.")
        return command(listOf(node, path) + args, env)
    }

    /** Resolves a path such as `node_modules/expo/bin/cli` from the app root or any ancestor (hoisted monorepos). */
    fun resolve(relative: String): File? =
        generateSequence(app.root) { it.parentFile }.map { File(it, relative) }.firstOrNull { it.exists() }

    fun command(command: List<String>, env: Map<String, String> = emptyMap()): GeneralCommandLine {
        val line = GeneralCommandLine(command)
            .withWorkDirectory(app.root)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(Charsets.UTF_8)
        val nodeDir = File(node).parentFile?.path
        val currentPath = EnvironmentUtil.getValue("PATH") ?: System.getenv("PATH") ?: ""
        if (nodeDir != null) line.withEnvironment("PATH", "$nodeDir${File.pathSeparator}$currentPath")
        line.withEnvironment(env)
        return line
    }

    /** `sh -c <command>` for user-supplied commands. */
    fun shell(command: String, env: Map<String, String> = emptyMap()): GeneralCommandLine =
        command(listOf("/bin/sh", "-c", command), env)

    val expoCli: String get() = "node_modules/expo/bin/cli"
    val reactNativeCli: String get() = "node_modules/react-native/cli.js"
}
