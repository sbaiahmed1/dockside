package dev.dockside.daemon.editor

import dev.dockside.daemon.TestPipe
import dev.dockside.core.code.TextEdit
import dev.dockside.core.host.NoticeAction
import dev.dockside.core.host.NoticeLevel
import dev.dockside.daemon.protocol.Applied
import dev.dockside.daemon.protocol.Document
import dev.dockside.daemon.protocol.Documents
import dev.dockside.daemon.protocol.EditorProtocol
import dev.dockside.daemon.protocol.Edits
import dev.dockside.daemon.protocol.FileLine
import dev.dockside.daemon.protocol.Location
import dev.dockside.daemon.protocol.NoticeAnswer
import dev.dockside.daemon.protocol.Position
import dev.dockside.daemon.protocol.PropDeclaration
import dev.dockside.daemon.protocol.PropDeclarations
import dev.dockside.daemon.protocol.SecretValue
import dev.dockside.daemon.protocol.StoredSecret
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The bindings against a fake extension: a second RpcConnection on the other end of the pipes. */
class ClientBindingsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemonPipe = TestPipe()
    private val clientPipe = TestPipe()
    private val daemonOut = daemonPipe.output
    private val clientOut = clientPipe.output
    private val daemon = RpcConnection(MessageReader(clientPipe.input), MessageWriter(daemonOut), scope)
    private val client = RpcConnection(MessageReader(daemonPipe.input), MessageWriter(clientOut), scope)
    private val calls = ClientEditorCalls(daemon)
    private val seen = LinkedBlockingQueue<Any>()

    init {
        thread(isDaemon = true) { daemon.run() }
        thread(isDaemon = true) { client.run() }
    }

    @After
    fun tearDown() {
        runCatching { clientOut.close() }
        runCatching { daemonOut.close() }
        scope.cancel()
    }

    @Test
    fun `positions count lines from 0 and characters in UTF-16`() {
        val text = "a\r\n😀b\nc"
        assertEquals(Position(0, 0), ClientEditors.positionOf(text, 0))
        assertEquals(Position(1, 0), ClientEditors.positionOf(text, 3))
        assertEquals(Position(1, 2), ClientEditors.positionOf(text, 5))
        assertEquals(Position(2, 1), ClientEditors.positionOf(text, text.length))
    }

    @Test
    fun `an edit starts from the unsaved text and is applied by the editor`() = runBlocking {
        val file = Files.createTempFile("screen", ".tsx").toFile().apply { writeText("on disk") }
        client.handle(EditorProtocol.unsavedDocuments) { Documents(listOf(Document(file.path, "line one\nunsaved text"))) }
        client.handle(EditorProtocol.applyEdits) { seen += it; Applied(true) }
        val editors = ClientEditors(calls)
        assertTrue(editors.edit("Rename", file.path) { text -> TextEdit(text.indexOf("text"), 4, "words") })
        val edits = seen.poll(5, TimeUnit.SECONDS) as Edits
        assertEquals("Rename", edits.label)
        val edit = edits.edits.single()
        assertEquals(Position(1, 8), edit.range.start)
        assertEquals(Position(1, 12), edit.range.end)
        assertEquals("words", edit.newText)
        assertEquals("on disk", file.readText())
        assertEquals(mapOf(file.path to "line one\nunsaved text"), editors.unsavedTexts())
    }

    @Test
    fun `without an editor that applies edits, the file is written`() = runBlocking {
        val file = Files.createTempFile("screen", ".tsx").toFile().apply { writeText("color: red") }
        assertTrue(ClientEditors(calls).edit("Color", file.path) { TextEdit(7, 3, "blue") })
        assertEquals("color: blue", file.readText())
        assertEquals(emptyMap<String, String>(), ClientEditors(calls).unsavedTexts())
    }

    @Test
    fun `code questions go out with 0-based lines`() = runBlocking {
        client.handle(EditorProtocol.declaredProps) {
            seen += it
            PropDeclarations(listOf(
                PropDeclaration("title", "string", optional = false),
                PropDeclaration("size", "\"sm\" | \"md\" | undefined", optional = true, defaultText = "'md'"),
                PropDeclaration("count", "number | undefined", optional = true, defaultText = "2"),
                PropDeclaration("onPress", "() => void", optional = true),
            ))
        }
        client.handle(EditorProtocol.spreadsProps) { seen += it; dev.dockside.daemon.protocol.Spreads(true) }
        client.handle(EditorProtocol.openLocation) { seen += it; Empty }
        val code = ClientCodeModel(calls)
        val declared = code.declaredProps("/a.tsx", 12)
        assertEquals(listOf("title", "size", "count", "onPress"), declared.map { it.name })
        // Classified here, as the JetBrains plugin does it: the extension sends the type checker's text.
        assertEquals(listOf("string", "string", "number", "function"), declared.map { it.type })
        assertEquals(listOf("sm", "md"), declared[1].choices)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("md"), declared[1].default)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(2.0), declared[2].default)
        assertEquals(FileLine("/a.tsx", 11), seen.poll(5, TimeUnit.SECONDS))
        assertTrue(code.spreadsProps("/a.tsx", 3))
        assertEquals(FileLine("/a.tsx", 2), seen.poll(5, TimeUnit.SECONDS))
        assertEquals(null, code.previewCallCount("/a.tsx"))
        ClientEditors(calls).openAtLine("/a.tsx", 4, 2)
        assertEquals(Location("/a.tsx", 4, 2), seen.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `the action the user picks in a notice runs`() {
        client.handle(EditorProtocol.notify) { notice -> NoticeAnswer(notice.actions.first { it.label == "Open" }.id) }
        val ran = LinkedBlockingQueue<String>()
        ClientNotifier(calls, scope).notify("Crash", "The app crashed", NoticeLevel.ERROR, listOf(
            NoticeAction("Ignore") { ran += "ignore" },
            NoticeAction("Open") { ran += "open" },
        ))
        assertEquals("open", ran.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `secrets are read from and stored in the editor, and cached`() {
        var reads = 0
        client.handle(EditorProtocol.secret) { reads++; SecretValue("token-1") }
        client.handle(EditorProtocol.storeSecret) { seen += it; Empty }
        val secrets = ClientSecrets(calls, scope)
        assertEquals("token-1", secrets.get("figma"))
        assertEquals("token-1", secrets.get("figma"))
        assertEquals(1, reads)
        secrets.set("figma", null)
        assertEquals(null, secrets.get("figma"))
        assertEquals(StoredSecret("figma", null), seen.poll(5, TimeUnit.SECONDS))
        assertFalse(reads > 1)
    }
}
