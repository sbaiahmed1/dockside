package dev.dockside.core.code

import kotlinx.serialization.json.JsonElement

/**
 * What the IDE knows about the project's code, for the core to ask. The JetBrains plugin answers from PSI;
 * the VS Code extension from the TypeScript compiler (the `editor.*` requests of the daemon protocol).
 */
interface CodeModel {
    /** How many `preview(…)` calls the file at [path] has now (null: it can't be read). */
    suspend fun previewCallCount(path: String): Int?

    /** The props the component of the `preview(…)` call at [line] (1-based) of [path] declares. */
    suspend fun declaredProps(path: String, line: Int): List<DeclaredProp>

    /** Whether the JSX element that starts on [line] (1-based) of [path] spreads props (`{...rest}`). */
    suspend fun spreadsProps(path: String, line: Int): Boolean
}

/** [type]: boolean, number, string or the kind of the rest (function, object). [choices]: a union of strings. */
data class DeclaredProp(val name: String, val type: String, val optional: Boolean, val default: JsonElement?, val choices: List<String> = emptyList())

/** For hosts without a code model: nothing is known. */
object NoCodeModel : CodeModel {
    override suspend fun previewCallCount(path: String): Int? = null
    override suspend fun declaredProps(path: String, line: Int): List<DeclaredProp> = emptyList()
    override suspend fun spreadsProps(path: String, line: Int): Boolean = false
}
