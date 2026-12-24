package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.Method
import dev.dockside.daemon.rpc.EMPTY
import kotlinx.serialization.Serializable

/** One key of a store; [value] null when the store holds none, [type] for MMKV (string, number, boolean). */
@Serializable
data class StorageEntryInfo(val key: String, val value: String? = null, val type: String? = null)

/** A key-value store: [kind] "asyncStorage", "mmkv" (with its [id]) or "secureStore" (the keys the app used). */
@Serializable
data class StorageStoreInfo(val kind: String, val id: String? = null, val label: String, val entries: List<StorageEntryInfo>)

/** The app's key-value stores and expo-sqlite databases; [error] when they could not be read. */
@Serializable
data class StorageContents(
    val stores: List<StorageStoreInfo>? = null,
    val databases: List<String>? = null,
    val error: String? = null,
)

@Serializable
data class StorageSetParams(
    val kind: String,
    val id: String? = null,
    val key: String,
    /** Null removes the key. */
    val value: String? = null,
    /** The value before an edit: JSON stored compact is saved back compact, and an edit must stay JSON. */
    val original: String? = null,
)

/** [value] is what was stored. */
@Serializable
data class StorageResult(val ok: Boolean, val value: String? = null, val error: String? = null)

@Serializable
data class StorageKeyParams(val key: String)

@Serializable
data class StorageQueryParams(val db: String, val sql: String)

/** Rows for a query (cells as text, null for NULL), [changes] for a write; [error] "SQL error: …". */
@Serializable
data class StorageQueryResult(
    val columns: List<String> = emptyList(),
    val rows: List<List<String?>> = emptyList(),
    val changes: Int? = null,
    val error: String? = null,
)

/** A folder of the app's files, relative to its data folder; "" for that one. */
@Serializable
data class AppFolder(val path: String = "")

@Serializable
data class AppFileInfo(val path: String, val folder: Boolean, val size: Long, val modifiedMillis: Long)

/** Folders first; [error] when they could not be read. [source]: whose files they are, for `storage.copyFile`. */
@Serializable
data class AppFileList(val files: List<AppFileInfo> = emptyList(), val error: String? = null, val source: String? = null)

/** Copies the app's file [path] to [to] on this computer, or to a temporary folder to look at it. Refused when the [source] of its list is no longer the device and app shown. */
@Serializable
data class CopyAppFile(val path: String, val to: String? = null, val source: String? = null)

/** [path]: where the copy is. */
@Serializable
data class CopiedAppFile(val path: String? = null, val error: String? = null)

/** The app's Async Storage, MMKV, SecureStore and expo-sqlite (docs/vscode/understand/storage.md). No events. */
object StorageProtocol {
    val list = Method("storage.list", EMPTY, StorageContents.serializer())
    val set = Method("storage.set", StorageSetParams.serializer(), StorageResult.serializer())

    /** SecureStore cannot list its keys: adds one to look at. */
    val watchSecureKey = Method("storage.watchSecureKey", StorageKeyParams.serializer(), StorageResult.serializer())
    val query = Method("storage.query", StorageQueryParams.serializer(), StorageQueryResult.serializer())

    /** These two need no running app. */
    val files = Method("storage.files", AppFolder.serializer(), AppFileList.serializer())
    val copyFile = Method("storage.copyFile", CopyAppFile.serializer(), CopiedAppFile.serializer())

    val all = listOf(list, set, watchSecureKey, query, files, copyFile)
}
