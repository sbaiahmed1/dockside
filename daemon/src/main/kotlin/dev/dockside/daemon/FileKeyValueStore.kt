package dev.dockside.daemon

import dev.dockside.core.host.KeyValueStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A project's remembered values (what the plugin keeps in PropertiesComponent), in one JSON file. Written on
 * each change: the values are few and change rarely (the selected device, dismissed hints).
 */
class FileKeyValueStore(private val file: File) : KeyValueStore {
    private val values = ConcurrentHashMap<String, String>(
        runCatching { Json.decodeFromString(SERIALIZER, file.readText()) }.getOrDefault(emptyMap()),
    )

    override fun get(key: String): String? = values[key]

    override fun set(key: String, value: String?) {
        val changed = if (value == null) values.remove(key) != null else values.put(key, value) != value
        if (changed) save()
    }

    @Synchronized
    private fun save() {
        file.parentFile.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(Json.encodeToString(SERIALIZER, values.toSortedMap()))
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    private companion object {
        val SERIALIZER = MapSerializer(String.serializer(), String.serializer())
    }
}
