package dev.dockside.ui

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/** Dockside's toolbar icons (16 px, with `_dark` variants picked up automatically). */
object DocksideIcons {
    private fun load(name: String): Icon = IconLoader.getIcon("/icons/$name.svg", DocksideIcons::class.java)

    // Devices
    @JvmField val Phone = load("phone")
    @JvmField val RefreshDevices = load("refreshDevices")
    @JvmField val DeviceSettings = load("settings")
    @JvmField val Power = load("power")

    // App
    @JvmField val Inspect = load("inspect")
    @JvmField val Rerenders = load("rerenders")
    @JvmField val Layout = load("layout")
    @JvmField val TouchAreas = load("touch")
    @JvmField val Design = load("design")
    @JvmField val Animations = load("animations")
    @JvmField val ReloadJs = load("reloadJs")
    @JvmField val DevMenu = load("devMenu")
    @JvmField val ClosePreview = load("closePreview")

    // Recording
    @JvmField val Screenshot = load("screenshot")
    @JvmField val Record = load("record")
    @JvmField val StopRecording = load("stopRecording")
    @JvmField val Replay = load("replay")

    // Hardware buttons
    @JvmField val Home = load("home")
    @JvmField val Back = load("back")
    @JvmField val RecentApps = load("recentApps")
    @JvmField val Rotate = load("rotate")
    @JvmField val Fold = load("fold")
    @JvmField val Lock = load("lock")
    @JvmField val VolumeDown = load("volumeDown")
    @JvmField val VolumeUp = load("volumeUp")
}
