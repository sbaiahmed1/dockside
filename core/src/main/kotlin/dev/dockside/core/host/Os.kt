package dev.dockside.core.host

/** The operating system this process runs on. */
object Os {
    private val name = System.getProperty("os.name").orEmpty().lowercase()
    val isMac: Boolean = name.startsWith("mac")
    val isLinux: Boolean = name.startsWith("linux")
    val isWindows: Boolean = name.startsWith("windows")
}
