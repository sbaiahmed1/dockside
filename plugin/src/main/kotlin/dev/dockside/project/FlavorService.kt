package dev.dockside.project

import dev.dockside.ide.DocksideSettings
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * The app's flavours and the one Run App uses: its variables go to every step that evaluates the
 * app config (reading the app's ID, prebuild, the build, the fingerprint and Metro).
 */
@Service(Service.Level.PROJECT)
class FlavorService(private val project: Project) {
    private val _flavors = MutableStateFlow<Flavors?>(null)
    /** Null when the app has no flavours (or they were not read yet). */
    val flavors: StateFlow<Flavors?> = _flavors.asStateFlow()

    private val _selected = MutableStateFlow<String?>(null)
    val selectedName: StateFlow<String?> = _selected.asStateFlow()

    /** Reads the flavours again (the config or scripts may have changed). */
    suspend fun refresh(): Flavors? = withContext(Dispatchers.IO) {
        val app = RnProjectDetector.detect(project)
        val found = app?.let { runCatching { FlavorDetector.detect(it.root) }.getOrNull() }
        _flavors.value = found
        _selected.value = current(found)?.name
        found
    }

    /** The chosen flavour: the saved choice when the app still has it, else the config's default, else the first. */
    private fun current(flavors: Flavors?): Flavor? {
        flavors ?: return null
        val saved = DocksideSettings.getInstance(project).state.flavor
        return flavors.named(saved) ?: flavors.named(flavors.default) ?: flavors.flavors.firstOrNull()
    }

    fun current(): Flavor? = current(_flavors.value)

    fun select(name: String) {
        DocksideSettings.getInstance(project).state.flavor = name
        _selected.value = current()?.name
    }

    /**
     * Chooses the flavour [name] for the next runs, reading the flavours first. Returns the chosen
     * flavour; fails with the flavours there are when the app has no such flavour.
     */
    suspend fun choose(name: String): Flavor {
        val found = refresh() ?: throw IllegalArgumentException("This app has no flavours.")
        val flavor = found.named(name) ?: found.flavors.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw IllegalArgumentException("No flavour $name. Flavours: ${found.flavors.joinToString(", ") { it.name }}.")
        select(flavor.name)
        return flavor
    }

    /** The variables of the chosen flavour (empty without flavours). */
    fun env(): Map<String, String> = current()?.env.orEmpty()

    companion object {
        fun getInstance(project: Project): FlavorService = project.service()

        /** One line per flavour (name, its variables, default / selected), after a line on where they were found. */
        fun describe(flavors: Flavors?, selected: String?): String {
            flavors ?: return "This app has no flavours: Run App uses its config as it is."
            val header = (flavors.variable?.let { "Variable $it" } ?: "eas.json build profiles") +
                (flavors.default?.let { ", default $it" } ?: "") + "; found in ${flavors.sources.joinToString(", ")}."
            return header + "\n" + flavors.flavors.joinToString("\n") { f ->
                listOfNotNull(
                    f.name,
                    f.env.entries.joinToString(" ") { "${it.key}=${it.value}" },
                    "default".takeIf { f.name == flavors.default },
                    "selected".takeIf { f.name == selected },
                ).joinToString("\t")
            }
        }
    }
}
