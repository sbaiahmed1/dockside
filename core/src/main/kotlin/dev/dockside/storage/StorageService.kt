package dev.dockside.storage

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.runtime.RuntimeBridge
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The app's storage (Async Storage, MMKV, SecureStore, SQLite), through the injected runtime. */
class StorageService(private val ctx: DocksideContext) {
    /** A key-value store: [kind] asyncStorage, mmkv (with [id]) or secureStore. */
    data class Store(val kind: String, val id: String?, val label: String, val entries: List<Entry>)

    data class Entry(val key: String, val value: String?, val type: String?)

    data class Contents(val stores: List<Store>, val databases: List<String>)

    data class QueryResult(val columns: List<String>, val rows: List<List<String?>>, val changes: Int?)

    private val bridge get() = RuntimeBridge.getInstance(ctx)

    suspend fun list(): Contents? {
        val first = bridge.callAsync("storageList", timeoutMillis = 30_000) as? JsonObject ?: return null
        // The files of the app's databases and MMKV stores, listed from the device (the app may not be
        // able to list them, and keeps no list of its MMKV stores).
        val dir = (first["sqliteDir"] as? JsonPrimitive)?.contentOrNull
        val files = dir?.let { runCatching { deviceFiles(it) }.getOrNull() }
        val raw = if (files != null && files.second.isNotEmpty()) {
            bridge.callAsync("storageList", buildJsonObject { put("mmkvIds", JsonArray(files.second.map { JsonPrimitive(it) })) }, timeoutMillis = 30_000) as? JsonObject ?: first
        } else first
        fun entries(a: JsonArray?) = a.orEmpty().map { e ->
            val o = e.jsonObject
            Entry(o["key"]!!.jsonPrimitive.content, o["value"]?.jsonPrimitive?.contentOrNull, o["type"]?.jsonPrimitive?.contentOrNull)
        }
        val stores = mutableListOf<Store>()
        (raw["asyncStorage"] as? JsonArray)?.let { stores += Store("asyncStorage", null, "Async Storage", entries(it)) }
        (raw["mmkv"] as? JsonArray)?.forEach { m ->
            val o = m.jsonObject
            val id = o["id"]!!.jsonPrimitive.content
            stores += Store("mmkv", id, "MMKV · $id", entries(o["entries"] as? JsonArray))
        }
        (raw["secureStore"] as? JsonArray)?.let { stores += Store("secureStore", null, "SecureStore (keys the app used)", entries(it)) }
        val databases = ((raw["sqlite"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content } + files?.first.orEmpty()).distinct().sorted()
        return Contents(stores, databases)
    }

    /**
     * The databases in [sqliteDir] and the MMKV stores in the "mmkv" folder next to it: on the iOS
     * simulator the folder is on this Mac; on Android it is read with `run-as` (debug builds).
     */
    private suspend fun deviceFiles(sqliteDir: String): Pair<List<String>, List<String>> {
        val devices = dev.dockside.device.DeviceManager.getInstance(ctx)
        val device = devices.selected.value ?: return emptyList<String>() to emptyList()
        val mmkvDir = java.io.File(sqliteDir).parent + "/mmkv"
        val (dbFiles, mmkvFiles) = when (device.platform) {
            dev.dockside.device.DevicePlatform.IOS -> java.io.File(sqliteDir).list().orEmpty().toList() to java.io.File(mmkvDir).list().orEmpty().toList()
            dev.dockside.device.DevicePlatform.ANDROID -> {
                val adb = devices.android.adbFor(device) ?: return emptyList<String>() to emptyList()
                val appId = (dev.dockside.project.AppRunner.getInstance(ctx).state.value as? dev.dockside.project.RunState.Launched)?.appId
                    ?: return emptyList<String>() to emptyList()
                suspend fun ls(path: String) = adb.shell("run-as", appId, "ls", path).stdout.lines().map { it.trim() }.filter { it.isNotEmpty() && "No such file" !in it }
                ls(sqliteDir) to ls(mmkvDir)
            }
        }
        return dbFiles.filter { Regex(""".*\.(db|sqlite|sqlite3)$""").matches(it) } to
            mmkvFiles.filter { !it.endsWith(".crc") && !it.startsWith(".") && it != "specialCharacter" }
    }

    /** Sets [key] to [value] in [store], or removes it when [value] is null. */
    suspend fun set(store: Store, key: String, value: String?): Boolean = set(store.kind, store.id, key, value)

    /** Sets [key] to [value] in the store of [kind] (and MMKV [id]), or removes it when [value] is null. */
    suspend fun set(kind: String, id: String?, key: String, value: String?): Boolean =
        bridge.callAsync("storageSet", buildJsonObject {
            put("kind", kind)
            id?.let { put("id", it) }
            put("key", key)
            if (value == null) put("value", JsonNull) else put("value", value)
        }, timeoutMillis = 15_000) != null

    /** Adds a SecureStore key to look at (SecureStore cannot list its keys). */
    suspend fun watchSecureKey(key: String) = bridge.callAsync("secureStoreKey", buildJsonObject { put("key", key) })

    suspend fun query(database: String, sql: String): QueryResult {
        val raw = bridge.callAsync("sqliteQuery", buildJsonObject { put("db", database); put("sql", sql) }, timeoutMillis = 30_000) as? JsonObject
            ?: error("No answer from the app")
        val columns = (raw["columns"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
        val rows = (raw["rows"] as? JsonArray).orEmpty().map { row -> row.jsonArray.map { (it as? JsonPrimitive)?.contentOrNull } }
        return QueryResult(columns, rows, (raw["changes"] as? JsonPrimitive)?.intOrNull)
    }

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()

    companion object : ServiceKey<StorageService>(::StorageService) {
    }
}
