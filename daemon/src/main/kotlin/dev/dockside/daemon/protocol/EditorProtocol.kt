package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Requests the daemon sends to the extension (docs/vscode/foundations/daemon-protocol.md, "Reverse requests").
// Lines and characters are 0-based, characters in UTF-16 code units, as VS Code's Position.

@Serializable
data class Paths(
    /** The documents asked about; empty: every document with unsaved changes. */
    val paths: List<String> = emptyList(),
)

@Serializable
data class Document(val path: String, val text: String)

@Serializable
data class Documents(val documents: List<Document>)

@Serializable
data class Position(val line: Int, val character: Int)

@Serializable
data class Range(val start: Position, val end: Position)

@Serializable
data class Edit(val path: String, val range: Range, val newText: String)

/** Applied as one undoable WorkspaceEdit named [label]. */
@Serializable
data class Edits(val label: String, val edits: List<Edit>)

@Serializable
data class Applied(val applied: Boolean)

@Serializable
data class FilePath(val path: String)

@Serializable
data class Count(val count: Int? = null)

@Serializable
data class FileLine(val path: String, val line: Int)

/**
 * A prop the component declares: [typeText] as the type checker writes it (the daemon makes the form's type and
 * choices of it, as the JetBrains plugin does), [defaultText] the source text of its default in the destructured
 * parameter (`size = 'md'` → `'md'`).
 */
@Serializable
data class PropDeclaration(
    val name: String,
    val typeText: String,
    val optional: Boolean,
    val defaultText: String? = null,
)

@Serializable
data class PropDeclarations(val props: List<PropDeclaration>)

@Serializable
data class Spreads(val spreads: Boolean)

@Serializable
data class Location(val path: String, val line: Int, val column: Int = 0)

@Serializable
data class Tab(val tab: String)

@Serializable
enum class NoticeLevel { @SerialName("info") INFO, @SerialName("warning") WARNING, @SerialName("error") ERROR }

@Serializable
data class NoticeAction(val id: String, val label: String)

@Serializable
data class Notice(val level: NoticeLevel, val title: String, val text: String, val actions: List<NoticeAction> = emptyList())

@Serializable
data class NoticeAnswer(
    /** The action the user chose, if any. */
    val action: String? = null,
)

@Serializable
data class SecretKey(val key: String)

@Serializable
data class SecretValue(val value: String? = null)

@Serializable
data class StoredSecret(val key: String, val value: String? = null)

object EditorProtocol {
    val unsavedDocuments = Method("editor.unsavedDocuments", Paths.serializer(), Documents.serializer())
    val applyEdits = Method("editor.applyEdits", Edits.serializer(), Applied.serializer())
    val previewCallCount = Method("editor.previewCallCount", FilePath.serializer(), Count.serializer())
    val declaredProps = Method("editor.declaredProps", FileLine.serializer(), PropDeclarations.serializer())
    /** Whether the JSX tag on that line passes props by spreading (`{...props}`). */
    val spreadsProps = Method("editor.spreadsProps", FileLine.serializer(), Spreads.serializer())
    val openLocation = Method("editor.openLocation", Location.serializer(), EMPTY)
    val showTab = Method("editor.showTab", Tab.serializer(), EMPTY)
    val notify = Method("editor.notify", Notice.serializer(), NoticeAnswer.serializer())
    /** A secret from VS Code's SecretStorage (the Figma token). */
    val secret = Method("editor.secret", SecretKey.serializer(), SecretValue.serializer())
    /** Stores a secret in VS Code's SecretStorage; a null value deletes it. */
    val storeSecret = Method("editor.storeSecret", StoredSecret.serializer(), EMPTY)
    val readClipboard = Method("editor.readClipboard", EMPTY, ClipboardText.serializer())
    val writeClipboard = Method("editor.writeClipboard", ClipboardText.serializer(), EMPTY)
}
