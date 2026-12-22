package dev.dockside.secrets

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.ToolError
import dev.dockside.project.AppRunner
import java.io.File
import java.net.URLEncoder
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Passwords and keys an agent uses by name: it writes `{{secret:APP_PASSWORD}}`, Dockside puts the value in on this
 * Mac ([fill]), and puts the name back wherever the value shows in what the agent reads ([hide]).
 *
 * This keeps values out of transcripts. It is no wall against an agent that wants one: code it runs in the app can
 * read what the app holds and write it in another form.
 */
class Secrets internal constructor(private val values: Map<String, String>) {
    val names: List<String> get() = values.keys.sorted()

    /** [text] with each `{{secret:NAME}}` replaced by its value. */
    fun fill(text: String): String = PLACEHOLDER.replace(text) { match ->
        val name = match.groupValues[1].uppercase()
        values[name] ?: throw ToolError(
            "There is no secret $name. ${if (values.isEmpty()) "None is defined" else "There are: ${names.joinToString()}"}. " +
                "Ask the user to define $PREFIX$name in .env.local or $name in ~/.dockside/secrets.env, not to tell you the value.")
    }

    /** What each value looks like where it may show, the longest first so that none is hidden in part. */
    private val patterns: List<Pair<Regex, String>> by lazy {
        values.filter { it.value.length >= MIN_LENGTH }
            .flatMap { (name, value) -> forms(value).map { it to "{{secret:$name}}" } }
            .distinctBy { it.first }.sortedByDescending { it.first.length }
            .map { (form, placeholder) -> pattern(form) to placeholder }
    }

    /** [text] with every value put back to its name. */
    fun hide(text: String): String = patterns.fold(text) { t, (pattern, placeholder) -> pattern.replace(t) { placeholder } }

    /** Every string in [element], at any depth. */
    fun hide(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (_, value) -> hide(value) })
        is JsonArray -> JsonArray(element.map(::hide))
        is JsonPrimitive -> if (element.isString) JsonPrimitive(hide(element.content)) else element
    }

    /** A short value is only hidden where it stands alone: "1234" is also part of many a number. */
    private fun pattern(form: String): Regex {
        val exact = asTyped(form)
        return Regex(if (form.length < LONG) "(?<![\\p{L}\\p{N}])$exact(?![\\p{L}\\p{N}])" else exact, RegexOption.IGNORE_CASE)
    }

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
                form[i].isWhitespace() -> 1 to """[\s\u00A0\u202F]+"""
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
        private const val LONG = 6
        private val PLACEHOLDER = Regex("""\{\{\s*secret:([A-Za-z0-9_]+)\s*\}\}""")

        fun hasPlaceholder(text: String): Boolean = PLACEHOLDER.containsMatchIn(text)

        /** The file of secrets for every project. */
        private fun userFile() = File(System.getProperty("user.home"), ".dockside/secrets.env")

        /**
         * The secrets defined now, the first of these that has a name winning: `DOCKSIDE_SECRET_<NAME>` in the
         * shell's environment, in the project's `.env.local`, in its `.env`, and `<NAME>` in `~/.dockside/secrets.env`.
         */
        fun of(ctx: DocksideContext): Secrets =
            load(Dockside.host.shellEnvironment(), listOfNotNull(AppRunner.getInstance(ctx).app?.root, ctx.root).distinct(), userFile())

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
            return setOf(value, json(value), json(json(value)), json(value).replace("/", "\\/"), form, form.replace("+", "%20"), component) + base64(value)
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

        /** A shorter piece could be part of anything. */
        private const val MIN_BASE64 = 8
    }
}
