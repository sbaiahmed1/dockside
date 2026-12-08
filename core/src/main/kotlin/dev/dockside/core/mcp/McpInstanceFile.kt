package dev.dockside.core.mcp

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * `~/.dockside/instances/<pid>.json`: where a running IDE's MCP server listens, its key and its open
 * projects. `dockside-mcp` reads these files, so its setup never names a port or key. Only the user can
 * read them; the file goes when the IDE closes.
 */
class McpInstanceFile(val file: File = File(instancesDir(), "${ProcessHandle.current().pid()}.json")) {
    /** Writes the file again (whole, so a reader never sees half of it). */
    fun write(port: Int, token: String, protocol: Int, version: String, ide: String, projects: List<McpProject<*>>) {
        val json = buildJsonObject {
            put("pid", ProcessHandle.current().pid())
            put("port", port)
            put("token", token)
            put("protocol", protocol)
            put("version", version)
            put("ide", ide)
            putJsonArray("projects") {
                for (p in projects) addJsonObject { put("name", p.name); put("path", p.path) }
            }
        }
        writePrivately(file, json.toString())
    }

    fun delete() {
        file.delete()
    }

    companion object {
        fun instancesDir(): File = File(System.getProperty("user.home"), ".dockside/instances")

        /** Written whole (a reader never sees half a file) and readable by the user only: it holds the key. */
        fun writePrivately(file: File, text: String) {
            val dir = file.parentFile
            dir.mkdirs()
            runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------")) }
            val temp = File(dir, ".${file.name}.tmp")
            temp.delete()
            runCatching { Files.createFile(temp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) }
                .onFailure { temp.createNewFile() }
            temp.writeText(text)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
