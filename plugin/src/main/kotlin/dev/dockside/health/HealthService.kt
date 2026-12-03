package dev.dockside.health

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import dev.dockside.project.AppRunner
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProject
import dev.dockside.project.RnProjectDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The Health tab's work: Expo Doctor, and upgrading Expo or React Native to a version the developer
 * picks (every newer SDK is offered, the next one recommended), reviewed before anything changes.
 * Also what Tools › Run Expo Doctor and Tools › Upgrade Expo / React Native start.
 */
@Service(Service.Level.PROJECT)
class HealthService(private val project: Project, private val scope: CoroutineScope) {
    /** What the app uses now: installed versions where node_modules has them, else as declared. */
    data class Versions(val expo: String?, val reactNative: String?)

    sealed interface Doctor {
        data object Idle : Doctor
        data object Running : Doctor
        data object NotExpo : Doctor
        data class Done(val report: ExpoDoctor.Report) : Doctor
    }

    sealed interface Targets {
        data object Idle : Targets
        data object Loading : Targets
        data class Loaded(val expo: Boolean, val current: String, val targets: List<UpgradeAssistant.Target>) : Targets
        data class Failed(val message: String) : Targets
    }

    sealed interface Upgrade {
        data object None : Upgrade
        data class Planning(val target: String) : Upgrade
        data class Ready(val plan: UpgradeAssistant.Plan, val expo: Boolean) : Upgrade
        data class Installing(val plan: UpgradeAssistant.Plan) : Upgrade
        data class Installed(val plan: UpgradeAssistant.Plan, val ok: Boolean) : Upgrade
        data class Failed(val message: String) : Upgrade
    }

    private val _doctor = MutableStateFlow<Doctor>(Doctor.Idle)
    val doctor: StateFlow<Doctor> = _doctor.asStateFlow()
    private val _targets = MutableStateFlow<Targets>(Targets.Idle)
    val targets: StateFlow<Targets> = _targets.asStateFlow()
    private val _upgrade = MutableStateFlow<Upgrade>(Upgrade.None)
    val upgrade: StateFlow<Upgrade> = _upgrade.asStateFlow()
    /** The install's output, as it comes. */
    private val _output = MutableStateFlow("")
    val output: StateFlow<String> = _output.asStateFlow()

    private fun app(): RnProject? = AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project)

    fun versions(): Versions? {
        val app = app() ?: return null
        fun installed(pkg: String, declared: String?): String? {
            val file = generateSequence(app.root) { it.parentFile }.map { File(it, "node_modules/$pkg/package.json") }.firstOrNull { it.isFile }
            val version = file?.let { Regex(""""version"\s*:\s*"([^"]+)"""").find(it.readText())?.groupValues?.get(1) }
            return version ?: declared
        }
        return Versions(app.expoVersion?.let { installed("expo", it) }, installed("react-native", app.reactNativeVersion))
    }

    fun runDoctor() {
        if (_doctor.value == Doctor.Running) return
        _doctor.value = Doctor.Running
        scope.launch(Dispatchers.IO) {
            val report = runCatching { ExpoDoctor.run(project) }.getOrNull()
            _doctor.value = if (report == null) Doctor.NotExpo else Doctor.Done(report)
        }
    }

    fun checkVersions() {
        if (_targets.value == Targets.Loading) return
        _targets.value = Targets.Loading
        scope.launch(Dispatchers.IO) {
            val versions = versions()
            val expo = versions?.expo
            val current = expo ?: versions?.reactNative
            if (current == null) {
                _targets.value = Targets.Failed("No React Native app found in this project.")
                return@launch
            }
            val list = if (expo != null) UpgradeAssistant.expoTargets(expo) else UpgradeAssistant.reactNativeTargets(current)
            // Each SDK's React Native version, to show what an upgrade brings.
            val withRn = if (expo != null) list.map { t -> async { t.copy(reactNative = UpgradeAssistant.reactNativeForExpo(t.version)) } }.awaitAll() else list
            _targets.value = Targets.Loaded(expo != null, current, withRn)
        }
    }

    /** Works out what upgrading to [target] changes; nothing is written yet. */
    fun plan(target: String) {
        val loaded = _targets.value as? Targets.Loaded ?: return
        val root = app()?.root ?: return
        _upgrade.value = Upgrade.Planning(target)
        scope.launch(Dispatchers.IO) {
            val plan = runCatching { if (loaded.expo) UpgradeAssistant.expoPlan(root, target) else UpgradeAssistant.reactNativePlan(root, target) }.getOrNull()
            _upgrade.value = if (plan == null) Upgrade.Failed("The upgrade to $target could not be planned: no network, or the version was not found.")
            else Upgrade.Ready(plan, loaded.expo)
        }
    }

    fun cancelPlan() {
        if (_upgrade.value is Upgrade.Ready || _upgrade.value is Upgrade.Failed) _upgrade.value = Upgrade.None
    }

    /** package.json as it is now, and as the plan leaves it. */
    fun packageJsonChange(plan: UpgradeAssistant.Plan): Pair<String, String>? {
        val file = File(app()?.root ?: return null, "package.json").takeIf { it.isFile } ?: return null
        val before = file.readText()
        return before to UpgradeAssistant.applied(before, plan)
    }

    /** Writes the plan into package.json (one undoable edit), then installs. Call on the UI thread. */
    fun apply(plan: UpgradeAssistant.Plan) {
        val app = app() ?: return
        val file = File(app.root, "package.json")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) ?: return
        val document = FileDocumentManager.getInstance().getDocument(vf) ?: return
        val after = UpgradeAssistant.applied(document.text, plan)
        WriteCommandAction.runWriteCommandAction(project, "Upgrade to ${plan.target}", null, { document.setText(after) })
        FileDocumentManager.getInstance().saveDocument(document)
        install(app, plan)
    }

    private fun install(app: RnProject, plan: UpgradeAssistant.Plan) {
        _upgrade.value = Upgrade.Installing(plan)
        _output.value = ""
        scope.launch(Dispatchers.IO) {
            val command = if (File(app.root, "node_modules/expo").isDirectory || app.expoVersion != null) "npm install && npx --yes expo install --fix" else "npm install"
            _output.value = "$ $command\n"
            val ok = runCatching {
                val handler = OSProcessHandler(NodeCommands(project, app).shell(command, mapOf("EXPO_NO_TELEMETRY" to "1", "CI" to "1")))
                handler.addProcessListener(object : ProcessAdapter() {
                    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                        val text = event.text.replace(Regex("\u001B\\[[0-9;]*[A-Za-z]"), "")
                        _output.value = (_output.value + text).takeLast(MAX_OUTPUT)
                    }
                })
                handler.startNotify()
                handler.waitFor(INSTALL_TIMEOUT_MS) && handler.exitCode == 0
            }.getOrElse {
                _output.value += "\n${it.message}"
                false
            }
            _upgrade.value = Upgrade.Installed(plan, ok)
            // The installed versions changed: list what is newer than them now.
            if (ok) checkVersions()
        }
    }

    companion object {
        const val MAX_OUTPUT = 200_000
        const val INSTALL_TIMEOUT_MS = 15L * 60_000

        fun getInstance(project: Project): HealthService = project.service()
    }
}
