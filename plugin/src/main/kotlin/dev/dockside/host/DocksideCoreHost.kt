package dev.dockside.host

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.KeyValueStore
import dev.dockside.core.host.SecretStore
import java.io.File

/** Builds the core's [DocksideContext] for an IDE project. */
@Service(Service.Level.PROJECT)
class DocksideCoreHost(project: Project) {
    val context = DocksideContext(
        name = project.name,
        root = project.guessProjectDir()?.path?.let(::File),
        kv = PropertiesKeyValueStore(project),
        secrets = PasswordSafeSecretStore,
        code = dev.dockside.ide.PsiCodeModel(project),
        editors = dev.dockside.ide.IntellijEditors(project),
        debugger = dev.dockside.ide.IntellijJsDebugger(project),
    )
}

/** The core's view of this project. */
val Project.dockside: DocksideContext get() = service<DocksideCoreHost>().context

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
