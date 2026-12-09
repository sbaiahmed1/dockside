package dev.dockside.daemon.editor

import dev.dockside.core.code.CodeModel
import dev.dockside.core.code.DeclaredProp
import dev.dockside.core.code.DiskEditors
import dev.dockside.core.code.Editors
import dev.dockside.core.code.NoCodeModel
import dev.dockside.core.code.TextEdit
import dev.dockside.core.host.LogNotifier
import dev.dockside.core.host.NoticeAction
import dev.dockside.core.host.NoticeLevel
import dev.dockside.core.host.Notifier
import dev.dockside.core.host.SecretStore
import dev.dockside.core.host.UiRequests
import dev.dockside.core.host.docksideLogger
import dev.dockside.daemon.protocol.Document
import dev.dockside.daemon.protocol.Edit
import dev.dockside.daemon.protocol.EditorProtocol
import dev.dockside.daemon.protocol.Edits
import dev.dockside.daemon.protocol.FileLine
import dev.dockside.daemon.protocol.FilePath
import dev.dockside.daemon.protocol.Location
import dev.dockside.daemon.protocol.Notice
import dev.dockside.daemon.protocol.Paths
import dev.dockside.daemon.protocol.Position
import dev.dockside.daemon.protocol.Range
import dev.dockside.daemon.protocol.SecretKey
import dev.dockside.daemon.protocol.StoredSecret
import dev.dockside.daemon.protocol.Tab
import dev.dockside.daemon.rpc.Method
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.preview.DeclaredProps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import dev.dockside.daemon.protocol.NoticeAction as ProtocolAction
import dev.dockside.daemon.protocol.NoticeLevel as ProtocolLevel

/**
 * The extension's side of core's editor interfaces, through the `editor.*` reverse requests. A client that does not
 * answer one (an older extension, a test client) gets core's default behaviour for it instead.
 */
class ClientEditorCalls(private val connection: RpcConnection) {
    private val log = docksideLogger<ClientEditorCalls>()

    /** [method]'s answer, or null when the client can't give one (it does not know the method, or is gone). */
    suspend fun <P, R> ask(method: Method<P, R>, params: P, timeoutMs: Long = 30_000): R? = try {
        withTimeout(timeoutMs) { connection.request(method, params) }
    } catch (e: RpcException) {
        if (e.code != RpcErrors.METHOD_NOT_FOUND) log.info("${method.name} failed: ${e.message}")
        null
    } catch (e: IOException) {
        null
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        log.info("${method.name} got no answer in $timeoutMs ms")
        null
    }
}

class ClientEditors(private val calls: ClientEditorCalls) : Editors {
    override suspend fun unsavedTexts(): Map<String, String> =
        calls.ask(EditorProtocol.unsavedDocuments, Paths())?.documents?.associate { it.path to it.text }.orEmpty()

    override suspend fun edit(label: String, path: String, change: (text: String) -> TextEdit?): Boolean {
        val unsaved = calls.ask(EditorProtocol.unsavedDocuments, Paths(listOf(path)))
        val text = unsaved?.documents?.firstOrNull { it.path == path }?.text ?: File(path).readText()
        val edit = change(text) ?: return false
        val answer = calls.ask(EditorProtocol.applyEdits, Edits(label, listOf(Edit(path, rangeOf(text, edit.offset, edit.length), edit.text))))
            ?: return DiskEditors.edit(label, path) { edit }
        return answer.applied
    }

    override fun written(path: String) {}

    override suspend fun openAtOffset(path: String, offset: Int) {
        val position = positionOf(File(path).readText(), offset)
        calls.ask(EditorProtocol.openLocation, Location(path, position.line, position.character))
    }

    override suspend fun openAtLine(path: String, line: Int, column: Int) {
        calls.ask(EditorProtocol.openLocation, Location(path, line, column))
    }

    companion object {
        /** The 0-based line and UTF-16 character of [offset] in [text], as VS Code counts them. */
        fun positionOf(text: String, offset: Int): Position {
            val at = offset.coerceIn(0, text.length)
            val lineStart = text.lastIndexOf('\n', at - 1) + 1
            var line = 0
            for (i in 0 until lineStart) if (text[i] == '\n') line++
            return Position(line, at - lineStart)
        }

        fun rangeOf(text: String, offset: Int, length: Int) = Range(positionOf(text, offset), positionOf(text, offset + length))
    }
}

/** Code questions the TypeScript service in the extension answers; lines go out 0-based. */
class ClientCodeModel(private val calls: ClientEditorCalls) : CodeModel {
    override suspend fun previewCallCount(path: String): Int? =
        calls.ask(EditorProtocol.previewCallCount, FilePath(path))?.count

    override suspend fun declaredProps(path: String, line: Int): List<DeclaredProp> =
        calls.ask(EditorProtocol.declaredProps, FileLine(path, line - 1))?.props?.map { p ->
            val (type, choices) = DeclaredProps.classify(p.typeText)
            DeclaredProp(p.name, type, p.optional, p.defaultText?.let(DeclaredProps::literal), choices)
        }
            ?: NoCodeModel.declaredProps(path, line)

    override suspend fun spreadsProps(path: String, line: Int): Boolean =
        calls.ask(EditorProtocol.spreadsProps, FileLine(path, line - 1))?.spreads ?: NoCodeModel.spreadsProps(path, line)
}

/** Notices as VS Code messages; the action the user picks runs here. */
class ClientNotifier(private val calls: ClientEditorCalls, private val scope: CoroutineScope) : Notifier {
    override fun notify(title: String, text: String, level: NoticeLevel, actions: List<NoticeAction>) {
        scope.launch {
            val ids = actions.mapIndexed { i, a -> ProtocolAction("a$i", a.label) }
            // A notice may stay up a long time: no timeout on the answer.
            val answer = calls.ask(EditorProtocol.notify, Notice(ProtocolLevel.valueOf(level.name), title, text, ids), timeoutMs = Long.MAX_VALUE)
            if (answer == null) {
                LogNotifier.notify(title, text, level, actions)
                return@launch
            }
            val chosen = answer.action?.let { id -> ids.indexOfFirst { it.id == id } } ?: -1
            actions.getOrNull(chosen)?.let { runCatching { it.run() } }
        }
    }
}

class ClientUi(private val calls: ClientEditorCalls, private val scope: CoroutineScope) : UiRequests {
    override fun showTab(title: String) {
        scope.launch { calls.ask(EditorProtocol.showTab, Tab(title)) }
    }
}

/**
 * Secrets in VS Code's SecretStorage. core reads them synchronously (off the protocol's reader thread), so a read
 * waits for the answer; values are cached for the life of the daemon.
 */
class ClientSecrets(private val calls: ClientEditorCalls, private val scope: CoroutineScope) : SecretStore {
    private val cache = ConcurrentHashMap<String, Value>()

    private data class Value(val value: String?)

    override fun get(name: String): String? = cache.getOrPut(name) {
        Value(runBlocking(Dispatchers.IO) { calls.ask(EditorProtocol.secret, SecretKey(name), timeoutMs = 10_000)?.value })
    }.value

    override fun set(name: String, value: String?) {
        cache[name] = Value(value)
        scope.launch { calls.ask(EditorProtocol.storeSecret, StoredSecret(name, value)) }
    }
}
