package dev.dockside.core.settings

import dev.dockside.core.host.DocksideContext

/**
 * What Dockside remembers for a project that is not a choice on the settings page: the chosen flavour and the
 * bundler port picked automatically. They live in the project's [DocksideContext.kv], so they never end up in a
 * settings file a team shares (VS Code's `.vscode/settings.json`). Versions before this kept them in
 * [ProjectSettings]: a value found there is moved to the store the first time it is read.
 */
class Remembered(private val ctx: DocksideContext) {
    /** The chosen flavour; empty = the app config's default. */
    var flavor: String
        get() = read(FLAVOR, { flavor }, { flavor = "" }) ?: ""
        set(value) {
            ctx.kv.set(FLAVOR, value.ifEmpty { null })
            ctx.settings.state.flavor = ""
        }

    /** The port picked automatically last time, preferred again while it is free; 0 = none yet. */
    var autoMetroPort: Int
        get() = read(AUTO_METRO_PORT, { autoMetroPort.takeIf { it > 0 }?.toString() ?: "" }, { autoMetroPort = 0 })?.toIntOrNull() ?: 0
        set(value) {
            ctx.kv.set(AUTO_METRO_PORT, value.takeIf { it > 0 }?.toString())
            ctx.settings.state.autoMetroPort = 0
        }

    private fun read(key: String, old: ProjectSettings.() -> String, clear: ProjectSettings.() -> Unit): String? {
        ctx.kv.get(key)?.let { return it }
        val settings = ctx.settings.state
        val value = settings.old().ifEmpty { return null }
        ctx.kv.set(key, value)
        settings.clear()
        return value
    }

    companion object {
        const val FLAVOR = "dockside.flavor"
        const val AUTO_METRO_PORT = "dockside.metro.autoPort"
    }
}

val DocksideContext.remembered: Remembered get() = Remembered(this)
