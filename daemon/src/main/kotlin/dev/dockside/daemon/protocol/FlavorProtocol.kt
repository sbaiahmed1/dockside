package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import dev.dockside.project.Flavors
import kotlinx.serialization.Serializable

@Serializable
data class FlavorItem(val name: String, val env: Map<String, String>)

/**
 * The app's flavours (docs/vscode/run-debug/flavours.md). [flavors] is empty when the app has none; [variable] is the
 * environment variable the config reads (null for eas.json profiles), [sources] where they were found, [selected] the
 * one Run App uses.
 */
@Serializable
data class FlavorState(
    val variable: String? = null,
    val flavors: List<FlavorItem> = emptyList(),
    val default: String? = null,
    val sources: List<String> = emptyList(),
    val selected: String? = null,
) {
    companion object {
        fun of(flavors: Flavors?, selected: String?) = FlavorState(
            flavors?.variable,
            flavors?.flavors.orEmpty().map { FlavorItem(it.name, it.env) },
            flavors?.default,
            flavors?.sources.orEmpty(),
            selected.takeIf { flavors != null },
        )
    }
}

@Serializable
data class FlavorList(val refresh: Boolean = false)

@Serializable
data class FlavorSelect(val name: String)

/** Build flavours: requests `flavor.…`, event `flavor/changed`. */
object FlavorProtocol {
    /** The flavours as last read; with `refresh`, read again first (the config or scripts changed). */
    val list = Method("flavor.list", FlavorList.serializer(), FlavorState.serializer())

    /** Chooses the flavour for the next runs; fails when the app has no such flavour. */
    val select = Method("flavor.select", FlavorSelect.serializer(), FlavorState.serializer())

    /** The flavours or the chosen one changed. */
    val changed = Event("flavor/changed", FlavorState.serializer())
}
