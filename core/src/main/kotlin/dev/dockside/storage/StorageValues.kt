package dev.dockside.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * How an edited value is stored, the same in both IDEs: JSON stored compact (as JSON.stringify writes it) is saved
 * back compact, so the app reads it as before; anything else is saved as written.
 */
object StorageValues {
    const val NOT_JSON = "This is no longer valid JSON"

    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** [text] as JSON when it is an object or an array, else null. */
    fun json(text: String?): JsonElement? =
        text?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }

    /** True when [original] holds JSON on one line. */
    fun isCompact(original: String) = json(original) != null && '\n' !in original

    /** The text to edit: JSON indented, anything else unchanged. */
    fun editable(original: String): String = json(original)?.let { pretty.encodeToString(JsonElement.serializer(), it) } ?: original

    /** Null when [edited] can be saved in place of [original], else why not. */
    fun check(original: String, edited: String): String? =
        if (json(original) != null && json(edited) == null) NOT_JSON else null

    /** The value to store for [edited] in place of [original]. */
    fun save(original: String, edited: String): String {
        if (!isCompact(original)) return edited
        val now = json(edited) ?: return edited
        return Json.encodeToString(JsonElement.serializer(), now)
    }
}
