package dev.dockside.core.host

import dev.dockside.core.code.CodeModel
import dev.dockside.core.code.DiskEditors
import dev.dockside.core.code.Editors
import dev.dockside.core.code.NoCodeModel
import dev.dockside.core.debug.JsDebugger
import dev.dockside.core.debug.NoJsDebugger
import java.io.File

/**
 * One open project, as the core sees it. The JetBrains plugin makes one per IDE project; the daemon one per
 * workspace folder. It grows as services move to core (docs/vscode/foundations/core-extraction.md).
 */
class DocksideContext(
    /** Display name, used in file names (build and Metro logs). */
    val name: String,
    /** The project's folder, when it has one. */
    val root: File?,
    /** Small per-project values that survive restarts (last device, presets, histories). */
    val kv: KeyValueStore,
    /** Secrets such as tokens, kept by the host's credential store and never in project files. */
    val secrets: SecretStore,
    /** What the IDE knows about the code (preview calls, props types). */
    val code: CodeModel = NoCodeModel,
    /** The IDE's editors: unsaved text, edits as the user would make them, showing a place in a file. */
    val editors: Editors = DiskEditors,
    /** The IDE's JavaScript debugger, attached to the app through the DevTools proxy. */
    val debugger: JsDebugger = NoJsDebugger,
)

/** String values by key. A null value removes the key. */
interface KeyValueStore {
    fun get(key: String): String?
    fun set(key: String, value: String?)

    fun getBoolean(key: String, default: Boolean): Boolean = get(key)?.toBooleanStrictOrNull() ?: default

    /** Stores [value], or removes the key when it equals [default] (the same as IntelliJ's PropertiesComponent). */
    fun setBoolean(key: String, value: Boolean, default: Boolean) = set(key, if (value == default) null else value.toString())
}

/** Secrets by name. A null value removes the secret. */
interface SecretStore {
    fun get(name: String): String?
    fun set(name: String, value: String?)
}

/** A store that lives as long as the process: for tests, and until the daemon persists its own. */
class InMemoryKeyValueStore : KeyValueStore {
    private val values = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = values[key]
    override fun set(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

/** Secrets kept in memory only. */
class InMemorySecretStore : SecretStore {
    private val values = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(name: String): String? = values[name]
    override fun set(name: String, value: String?) {
        if (value == null) values.remove(name) else values[name] = value
    }
}
