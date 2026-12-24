package dev.dockside.secrets

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.mcp.ToolError
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import java.io.File
import java.net.URLEncoder
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Passwords and keys an agent uses by name: it writes `{{secret:APP_PASSWORD}}`, Dockside puts the value in on this
 * Mac ([fill]), and puts the name back wherever the value shows in what the agent reads ([hide]).
 *
 * This keeps values out of transcripts. It is no wall against an agent that wants one: code it runs in the app can
 * read what the app holds and write it in another form.
 */
class Secrets internal constructor(
    private val values: Map<String, String>,
    /** Names and values that were defined before: no longer typed, still hidden in what was recorded then. */
    private val earlier: List<Pair<String, String>> = emptyList(),
) {
    val names: List<String> get() = values.keys.sorted()

    /** [text] with each `{{secret:NAME}}` replaced by its value. */
    fun fill(text: String): String = fill(text) { it }

    /** [pattern], a regular expression, with each name replaced by its value, which is no expression. */
    fun fillPattern(pattern: String): String = fill(pattern, ::literal)

    private fun fill(text: String, form: (String) -> String): String = PLACEHOLDER.replace(text) { match ->
        val name = match.groupValues[1].uppercase()
        values[name]?.let(form) ?: throw ToolError(
            "There is no secret $name. ${if (values.isEmpty()) "None is defined" else "There are: ${names.joinToString()}"}. " +
                "Ask the user to define $PREFIX$name in .env.local or $name in ~/.dockside/secrets.env, not to tell you the value.")
    }

    /**
     * One expression for all, so that what was put in is not searched again: a placeholder that is there already is
     * chosen before any value and stays, unless a value has one in it. Then what each value looks like where it may
     * show, the longest first so that none is hidden in part. Group n + 1 is the n-th of [shown].
     */
    private val shown: List<Shown> by lazy {
        (values.toList() + earlier).filter { it.second.length >= MIN_LENGTH }.flatMap { (name, value) ->
            forms(value).map { Shown(it, pattern(it), "{{secret:$name}}") } + base64(value).map { Shown(it, "(?-i:${Regex.escape(it)})", "{{secret:$name}}") }
        }.distinctBy { it.form }.sortedWith(compareByDescending<Shown> { hasPlaceholder(it.form) }.thenByDescending { it.form.length })
    }
    private val expression: Regex? by lazy {
        val (around, others) = shown.partition { hasPlaceholder(it.form) }
        fun groups(some: List<Shown>) = some.map { "(${it.pattern})" }
        if (shown.isEmpty()) null else Regex((groups(around) + PLACEHOLDER.pattern.replace("(", "(?:") + groups(others)).joinToString("|"), RegexOption.IGNORE_CASE)
    }

    /** A [form] of a value, the [pattern] that finds it, and the [name] put in its place. */
    private class Shown(val form: String, val pattern: String, val name: String)

    /** [text] with every value put back to its name. */
    fun hide(text: String): String = expression?.replace(text) { match ->
        val group = (1 until match.groups.size).firstOrNull { match.groups[it] != null }
        if (group == null) match.value else shown[group - 1].name
    } ?: text

    /** Whether a value shows in [file], text or not. Read in parts that overlap by [overlap], or by more than the longest value takes. */
    fun showIn(file: File, part: Int = 1 shl 20, overlap: Int = 1 shl 14): Boolean {
        if (expression == null) return false
        // A character takes up to 4 bytes.
        val shared = maxOf(overlap, shown.maxOf { it.form.length } * 4)
        file.inputStream().buffered().use { input ->
            var kept = ByteArray(0)
            while (true) {
                val read = input.readNBytes(part)
                if (read.isEmpty()) return false
                val bytes = kept + read
                val text = String(bytes, Charsets.UTF_8)
                if (hide(text) != text) return true
                kept = bytes.copyOfRange(maxOf(0, bytes.size - shared), bytes.size)
            }
        }
    }

    /**
     * What a person typed, with each value that is in it exactly, also one a secret had before, as [named]. Unlike in
     * [hide], a text that only looks like one, such as in capitals, stays: played again it must be the same. A value too
     * short to be told from other text counts when it is all that was typed.
     */
    fun nameTyped(typed: String, named: (String) -> String = { "{{secret:$it}}" }): String {
        val known = (values.toList() + earlier).filter { it.second.isNotEmpty() }
        known.firstOrNull { it.second == typed }?.let { return named(it.first) }
        val long = known.filter { it.second.length >= MIN_LENGTH }.sortedByDescending { it.second.length }
        if (long.isEmpty()) return typed
        val any = Regex(long.joinToString("|") { (_, value) -> Regex.escape(value).let { if (value.length < LONG) "(?<![\\p{L}\\p{N}])$it(?![\\p{L}\\p{N}])" else it } })
        return any.replace(typed) { match -> named(long.first { it.second == match.value }.first) }
    }

    /** The first [length] characters of [text], hidden before it is cut: half a value would not be known as one. */
    fun hideAndCut(text: String, length: Int): String = hide(text).take(length)

    /** [element] with its keys, strings and numbers hidden, at any depth. */
    fun hide(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(buildMap {
            for ((key, value) in element) {
                val hidden = hide(key)
                // Two keys can become one name: each keeps its value.
                val free = if (hidden !in this) hidden else generateSequence(2) { it + 1 }.map { "$hidden ($it)" }.first { it !in this }
                put(free, hide(value))
            }
        })
        is JsonArray -> JsonArray(element.map(::hide))
        is JsonNull -> element
        is JsonPrimitive -> hide(element.content).let { if (it == element.content) element else JsonPrimitive(it) }
    }

    /** A short value is only hidden where it stands alone: "1234" is also part of many a number. */
    private fun pattern(form: String): String = asTyped(form).let { if (form.length < LONG) "(?<![\\p{L}\\p{N}])$it(?![\\p{L}\\p{N}])" else it }

    /**
     * A regex for [form] also as a phone's keyboard rewrites it in a plain text field: curly quotes, a long dash, an
     * ellipsis, other spaces (the first letter as a capital is covered by ignoring case).
     */
    private fun asTyped(form: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < form.length) {
            val step = when {
                form.startsWith("...", i) -> 3 to """(?:\.\.\.|…)"""
                form.startsWith("--", i) -> 2 to "(?:--|[–—])"
                form[i] == '"' -> 1 to "[\"“”„«»']"
                form[i] == '\'' -> 1 to "['‘’‚ʼ]"
                // A run of spaces is one: two repeats in a row would try every way to share them.
                form[i].isWhitespace() -> (i until form.length).first { it + 1 == form.length || !form[it + 1].isWhitespace() } + 1 - i to """[\s\u00A0\u202F]+"""
                else -> 1 to Regex.escape(form[i].toString())
            }
            out.append(step.second)
            i += step.first
        }
        return out.toString()
    }

    companion object {
        const val PREFIX = "DOCKSIDE_SECRET_"
        /** A shorter value cannot be told from ordinary text. */
        const val MIN_LENGTH = 4
        /** A shorter value is hidden only where it stands alone. */
        const val LONG = 6
        private val PLACEHOLDER = Regex("""\{\{\s*secret:([A-Za-z0-9_]+)\s*\}\}""")

        /** [pattern] with each `{{secret:NAME}}` in it matching itself. */
        fun escaped(pattern: String): String = PLACEHOLDER.replace(pattern) { Regex.escape(it.value) }

        /** [text] as a regular expression for it alone, in Java and in JavaScript. */
        fun literal(text: String): String = text.replace(Regex("""[\\^$.|?*+()\[\]{}]""")) { "\\" + it.value }

        fun hasPlaceholder(text: String): Boolean = PLACEHOLDER.containsMatchIn(text)

        /** The file of secrets for every project. */
        private fun userFile() = File(System.getProperty("user.home"), ".dockside/secrets.env")

        /**
         * The secrets defined now, the first of these that has a name winning: `DOCKSIDE_SECRET_<NAME>` in the
         * shell's environment, in the project's `.env.local`, in its `.env`, and `<NAME>` in `~/.dockside/secrets.env`.
         */
        fun of(ctx: DocksideContext): Secrets = Project.getInstance(ctx).now()

        internal fun load(environment: Map<String, String>, roots: List<File>, userFile: File): Secrets {
            fun read(file: File) = if (file.isFile) runCatching { parse(file.readText()) }.getOrDefault(emptyMap()) else emptyMap()
            fun prefixed(vars: Map<String, String>) = vars.filterKeys { it.startsWith(PREFIX) }.mapKeys { it.key.removePrefix(PREFIX) }
            val sources = listOf(prefixed(environment)) + roots.flatMap { listOf(prefixed(read(File(it, ".env.local"))), prefixed(read(File(it, ".env")))) } +
                read(userFile).mapKeys { it.key.removePrefix(PREFIX) }
            val values = LinkedHashMap<String, String>()
            for (source in sources) for ((name, value) in source) if (value.isNotEmpty()) values.putIfAbsent(name.uppercase(), value)
            return Secrets(values)
        }

        private val LINE = Regex("""^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$""")
        private val DOUBLE_QUOTED = Regex(""""((?:[^"\\]|\\.)*)"\s*(?:#.*)?""")
        /** What double quotes escape; another backslash is part of the value. */
        private val ESCAPE = Regex("""\\(["\\n$`])""")
        private val SINGLE_QUOTED = Regex("""'([^']*)'\s*(?:#.*)?""")
        private val COMMENT = Regex("""\s+#.*$""")

        /** An env file, one variable a line. Quotes keep a value as it is, `#` and spaces included, as a password may need. */
        internal fun parse(text: String): Map<String, String> = text.lines().mapNotNull { line ->
            val (name, rest) = LINE.find(line)?.destructured ?: return@mapNotNull null
            val raw = rest.trim()
            name to (DOUBLE_QUOTED.matchEntire(raw)?.let { m -> m.groupValues[1].replace(ESCAPE) { if (it.groupValues[1] == "n") "\n" else it.groupValues[1] } }
                ?: SINGLE_QUOTED.matchEntire(raw)?.groupValues?.get(1)
                ?: raw.replace(COMMENT, ""))
        }.toMap()

        /** [value] as it is, inside JSON (also JSON in a JSON string), in a URL or a form, and in Base64. */
        private fun forms(value: String): Set<String> {
            fun json(text: String) = JsonPrimitive(text).toString().removeSurrounding("\"")
            val form = URLEncoder.encode(value, Charsets.UTF_8)
            // JavaScript's encodeURIComponent leaves these as they are.
            val component = form.replace("+", "%20").replace("%21", "!").replace("%27", "'").replace("%28", "(").replace("%29", ")").replace("%7E", "~")
            return setOf(value, json(value), json(json(value)), json(value).replace("/", "\\/"), form, form.replace("+", "%20"), component)
        }

        /**
         * [value] in Base64, plain and for URLs, padded or not, and as it shows inside a longer text that was
         * encoded whole, such as `user:password` in a Basic header. There three alignments are possible, and the
         * characters at its ends that also hold a neighbour's bits are left as they are.
         */
        private fun base64(value: String): Set<String> {
            val bytes = value.toByteArray()
            val whole = Base64.getEncoder().encodeToString(bytes)
            val inside = (0..2).map { before ->
                val encoded = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(before) + bytes)
                encoded.substring((before * 8 + 5) / 6, (before + bytes.size) * 8 / 6)
            }.filter { it.length >= MIN_BASE64 }
            return (listOf(whole, whole.trimEnd('=')) + inside).flatMap { listOf(it, it.replace('+', '-').replace('/', '_')) }.toSet()
        }

        /** The shortest piece that a value of [LONG] characters leaves; a shorter one could be part of anything. */
        private const val MIN_BASE64 = 7
    }

    /** A project's secrets: read again when asked, since the user edits the files, and the values they had before. */
    private class Project(private val ctx: DocksideContext) {
        private var values: Map<String, String> = emptyMap()
        private val earlier = LinkedHashSet<Pair<String, String>>()
        private var current = Secrets(emptyMap())
        private var readAt = 0L

        @Synchronized
        fun now(): Secrets {
            val time = System.nanoTime()
            if (readAt != 0L && time - readAt < READ_EVERY_NS) return current
            readAt = time
            // Before its first run the app may be in a folder inside the project's, which the settings can change.
            val app = AppRunner.getInstance(ctx).app?.root ?: runCatching { RnProjectDetector.detect(ctx)?.root }.getOrNull()
            val read = load(Dockside.host.shellEnvironment(), listOfNotNull(app, ctx.root).distinct(), userFile()).values
            if (read != values) {
                values.toList().filter { (name, value) -> read[name] != value }.forEach { earlier += it }
                while (earlier.size > MAX_EARLIER) earlier.remove(earlier.first())
                values = read
                current = Secrets(read, earlier.toList())
            }
            return current
        }

        companion object : ServiceKey<Project>(::Project) {
            /** Several answers in one call share a read. */
            private const val READ_EVERY_NS = 200_000_000L
            private const val MAX_EARLIER = 50
        }
    }
}
