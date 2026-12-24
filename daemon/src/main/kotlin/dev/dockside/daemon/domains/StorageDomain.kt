package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.AppFileInfo
import dev.dockside.daemon.protocol.AppFileList
import dev.dockside.daemon.protocol.CopiedAppFile
import dev.dockside.daemon.protocol.StorageContents
import dev.dockside.daemon.protocol.StorageEntryInfo
import dev.dockside.daemon.protocol.StorageProtocol
import dev.dockside.daemon.protocol.StorageQueryResult
import dev.dockside.daemon.protocol.StorageResult
import dev.dockside.daemon.protocol.StorageStoreInfo
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.storage.AppFiles
import dev.dockside.storage.StorageService
import dev.dockside.storage.StorageValues
import kotlinx.coroutines.CancellationException
import java.io.File

/** The app's storage, read and changed through its own modules (docs/vscode/understand/storage.md). */
class StorageDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = StorageService.getInstance(context())

    private fun files() = AppFiles.getInstance(context())

    private fun notConnected() = RuntimeBridge.getInstance(context()).client == null

    override fun register(connection: RpcConnection) {
        connection.handle(StorageProtocol.list) {
            if (notConnected()) return@handle StorageContents(error = NOT_CONNECTED)
            val contents = runCatching { service().list() }.getOrNull() ?: return@handle StorageContents(error = NOT_READ)
            StorageContents(contents.stores.map(::storeOf), contents.databases)
        }
        connection.handle(StorageProtocol.set) { p ->
            if (p.kind !in KINDS) return@handle StorageResult(false, error = "Unknown storage: ${p.kind}.")
            val value = if (p.value != null && p.original != null) {
                StorageValues.check(p.original, p.value)?.let { return@handle StorageResult(false, error = it) }
                StorageValues.save(p.original, p.value)
            } else p.value
            if (notConnected()) return@handle StorageResult(false, error = NOT_CONNECTED)
            runCatching { service().set(p.kind, p.id, p.key, value) }
                .fold({ if (it) StorageResult(true, value) else StorageResult(false, error = "The app did not answer.") }, { StorageResult(false, error = it.message) })
        }
        connection.handle(StorageProtocol.watchSecureKey) { p ->
            if (p.key.isBlank()) return@handle StorageResult(false, error = "No key.")
            if (notConnected()) return@handle StorageResult(false, error = NOT_CONNECTED)
            runCatching { service().watchSecureKey(p.key) }.fold({ StorageResult(true) }, { StorageResult(false, error = it.message) })
        }
        connection.handle(StorageProtocol.query) { p ->
            if (p.sql.isBlank()) return@handle StorageQueryResult(error = "SQL error: no statement.")
            if (notConnected()) return@handle StorageQueryResult(error = NOT_CONNECTED)
            runCatching { service().query(p.db, p.sql) }.fold(
                { StorageQueryResult(it.columns, it.rows, it.changes) },
                { StorageQueryResult(error = "SQL error: ${it.message}") },
            )
        }
        connection.handle(StorageProtocol.files) { p ->
            read({ AppFileList(error = it) }) { files().listing(p.path).let { l -> AppFileList(l.entries.map { AppFileInfo(it.path, it.folder, it.size, it.modifiedMillis) }, source = l.source) } }
        }
        connection.handle(StorageProtocol.copyFile) { p ->
            read({ CopiedAppFile(error = it) }) { CopiedAppFile(files().copy(p.path, p.to?.let(::File), p.source).path) }
        }
    }

    private suspend fun <T> read(failed: (String) -> T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(e.message ?: e.toString())
    }

    /** No events: views read on Refresh and after each change, as the plugin does. */
    override fun start(ctx: DocksideContext, events: EventHub) = Unit

    companion object {
        const val NOT_CONNECTED = "The app is not connected. Run it first."
        const val NOT_READ = "The app is not connected, or its storage could not be read."
        val KINDS = setOf("asyncStorage", "mmkv", "secureStore")

        fun storeOf(s: StorageService.Store) =
            StorageStoreInfo(s.kind, s.id, s.label, s.entries.map { StorageEntryInfo(it.key, it.value, it.type) })
    }
}
