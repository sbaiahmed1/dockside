package dev.dockside.core.host

import dev.dockside.core.code.CodeModel
import dev.dockside.core.code.DiskEditors
import dev.dockside.core.code.Editors
import dev.dockside.core.code.NoCodeModel
import dev.dockside.core.debug.JsDebugger
import dev.dockside.core.debug.NoJsDebugger
import dev.dockside.core.settings.InMemorySettingsStore
import dev.dockside.core.settings.SettingsStore
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * One open project, as the core sees it. The JetBrains plugin makes one per IDE project; the daemon one per
 * workspace folder. It holds what the host binds (storage, editors, debugger) and the project's services
 * ([ServiceKey]), which live as long as it: [close] closes them, newest first, and cancels [scope].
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
    /** Tells the user something outside Dockside's views. */
    val notifier: Notifier = LogNotifier,
    /** Asks the host's UI to show something. */
    val ui: UiRequests = NoUi,
    /** Files added, removed or renamed in the project. */
    val files: FileWatcher = NoFileWatcher,
    /** The Node interpreter the user configured, if any. */
    val node: NodeLocator = PathNode,
    /** A stable id of the project for folder names (CPU profiles, bug reports); IntelliJ's locationHash in the IDE. */
    val key: String = name,
    /** Per-project settings (build mode, ports, flavour, debugger). */
    val settings: SettingsStore = InMemorySettingsStore(),
    /** Where the project's services run their work; cancelled when the project closes. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Dockside $name")),
) : AutoCloseable {
    private val services = ConcurrentHashMap<ServiceKey<*>, Lazy<Any>>()
    private val made = ArrayList<Any>()
    private val closeActions = ArrayList<() -> Unit>()
    private val creating = ThreadLocal.withInitial { HashSet<ServiceKey<*>>() }

    @Volatile
    var isClosed: Boolean = false
        private set

    /** The service of [key], made by [create] the first time (one at a time per service, as IntelliJ does). */
    @Suppress("UNCHECKED_CAST")
    internal fun <T : Any> service(key: ServiceKey<T>, create: (DocksideContext) -> T): T {
        val holder = services.computeIfAbsent(key) {
            lazy {
                if (isClosed) throw CancellationException("The project $name is closed")
                val mine = creating.get()
                check(mine.add(key)) { "${key.javaClass.name} needs itself to be made: a cycle between services" }
                try {
                    create(this).also { synchronized(made) { made += it } }
                } finally {
                    mine.remove(key)
                }
            }
        }
        if (!holder.isInitialized() && key in creating.get()) {
            error("${key.javaClass.name} needs itself to be made: a cycle between services")
        }
        return holder.value as T
    }

    /** Runs [action] when the project closes, after its services are closed. */
    fun onClose(action: () -> Unit) {
        synchronized(closeActions) { closeActions += action }
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        val closing = synchronized(made) { made.reversed() }
        for (s in closing) if (s is AutoCloseable) runCatching { s.close() }.onFailure { docksideLog().warn("Could not close $s", it) }
        val actions = synchronized(closeActions) { closeActions.toList() }
        for (a in actions) runCatching(a).onFailure { docksideLog().warn("A close action failed", it) }
        scope.cancel()
    }
}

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
