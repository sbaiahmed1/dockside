package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import dev.dockside.router.CurrentRoute
import kotlinx.serialization.Serializable

/**
 * The app's current route: [display] is an Expo Router path such as `/explore`, or React Navigation route names
 * joined by ` › `; [names] are the focused route names from the root.
 */
@Serializable
data class Route(val display: String, val names: List<String>, val canGoBack: Boolean) {
    companion object {
        fun of(r: CurrentRoute) = Route(r.display, r.names, r.canGoBack)
    }
}

/** [current] is null while the app is not connected; [routesDir] is the Expo Router folder to watch, if any. */
@Serializable
data class RouterState(val current: Route? = null, val routes: List<String>, val routesDir: String? = null)

@Serializable
data class RouterChanged(val current: Route? = null, val routes: List<String>)

/** A path (`/shop/cart`), a deep link (`expoapp://explore`) or route names (`Home › Details`). */
@Serializable
data class OpenRoute(val target: String)

@Serializable
data class RouteList(val routes: List<String>)

object RouterProtocol {
    val state = Method("router.state", EMPTY, RouterState.serializer())

    /** Answers at once; a failure to open comes as a notice. */
    val open = Method("router.open", OpenRoute.serializer(), EMPTY)
    val back = Method("router.back", EMPTY, EMPTY)

    /** Reads Expo Router's routes folder again (the editor watches it). */
    val refreshRoutes = Method("router.refreshRoutes", EMPTY, RouteList.serializer())

    val changed = Event("router/changed", RouterChanged.serializer())
}
