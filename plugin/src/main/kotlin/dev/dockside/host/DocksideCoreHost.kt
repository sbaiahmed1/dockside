package dev.dockside.host

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.KeyValueStore
import dev.dockside.core.host.SecretStore
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * Builds the core's [DocksideContext] for an IDE project, and closes it (with the core's services of the
 * project) when the project closes.
 */
@Service(Service.Level.PROJECT)
class DocksideCoreHost(project: Project, scope: CoroutineScope) : Disposable {
    val context = DocksideContext(
        name = project.name,
        root = (project.guessProjectDir()?.path ?: project.basePath)?.let(::File),
        kv = PropertiesKeyValueStore(project),
        secrets = PasswordSafeSecretStore,
        code = dev.dockside.ide.PsiCodeModel(project),
        editors = dev.dockside.ide.IntellijEditors(project),
        debugger = dev.dockside.ide.IntellijJsDebugger(project),
        settings = object : SettingsStore {
            override val state get() = dev.dockside.ide.DocksideSettings.getInstance(project).state
        },
        notifier = dev.dockside.ide.IntellijNotifier(project),
        ui = dev.dockside.ide.IntellijUiRequests(project),
        files = dev.dockside.ide.IntellijFileWatcher(project),
        node = dev.dockside.ide.IntellijNodeLocator(project),
        key = project.locationHash,
        scope = scope,
    )

    private val relieving = java.util.concurrent.atomic.AtomicBoolean()

    /** Lets go of caches and the replay when the IDE runs low on memory (once the device window is open). */
    fun relieveOnLowMemory() {
        if (relieving.compareAndSet(false, true)) {
            com.intellij.openapi.util.LowMemoryWatcher.register({ dev.dockside.memory.MemoryRelief.getInstance(context).relieve() }, this)
        }
    }

    override fun dispose() = context.close()

    companion object {
        fun getInstance(project: Project): DocksideCoreHost = project.service()
    }
}

/** The core's view of this project. */
val Project.dockside: DocksideContext get() = service<DocksideCoreHost>().context

/** A core service of this project, for code that has the IDE's [Project] (the UI, actions, inspections). */
fun <T : Any> ServiceKey<T>.getInstance(project: Project): T = getInstance(project.dockside)

/** Project-level PropertiesComponent: the keys stay the same as before the core existed, so no data is lost. */
private class PropertiesKeyValueStore(private val project: Project) : KeyValueStore {
    override fun get(key: String): String? = PropertiesComponent.getInstance(project).getValue(key)
    override fun set(key: String, value: String?) = PropertiesComponent.getInstance(project).setValue(key, value)
}

/** The IDE's credential store, under the service name "Dockside — <name>" used before the core existed. */
private object PasswordSafeSecretStore : SecretStore {
    private fun attributes(name: String) = CredentialAttributes(generateServiceName("Dockside", name))
    override fun get(name: String): String? = PasswordSafe.instance.getPassword(attributes(name))
    override fun set(name: String, value: String?) = PasswordSafe.instance.setPassword(attributes(name), value)
}
