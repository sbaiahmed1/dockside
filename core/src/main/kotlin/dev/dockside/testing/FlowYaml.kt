package dev.dockside.testing

import dev.dockside.device.TouchPoint
import dev.dockside.network.RequestQuery
import dev.dockside.project.LaunchArguments
import dev.dockside.testing.FlowRecorder.Step
import java.util.Locale
import kotlin.math.roundToInt

/** A flow as read from its file: the app it is for, and its steps, with [Step.Unsupported] for each that Dockside cannot play. */
data class Flow(val appId: String?, val steps: List<Step>) {
    /** What to say of a flow that would pass whatever the app shows, null when it checks something. */
    val warning: String? get() = "It checks nothing: it passes as long as its steps can be done. Add assertVisible with what should be on the screen at the end."
        .takeIf { steps.none { it is Step.AssertVisible || it is Step.AssertNotVisible || it is Step.WaitUntil || it is Step.AssertRequest } }
        ?: "It checks requests only, which Maestro skips: there it passes as long as its steps can be done. Add assertVisible with what should be on the screen at the end."
            .takeIf { steps.none { it is Step.AssertVisible || it is Step.AssertNotVisible || it is Step.WaitUntil } }

    val unsupported: List<Step.Unsupported> get() = steps.filterIsInstance<Step.Unsupported>()
}

/**
 * Maestro's YAML (https://docs.maestro.dev), as far as Dockside plays it. What it does not know, a command or
 * an option of one, becomes a [Step.Unsupported] rather than being left out: a flow that skips a step may pass
 * though the app is broken.
 */
object FlowYaml {
    /** Options that change how Maestro reports or retries a step, not what it does. */
    private val HARMLESS = setOf("label", "waitToSettleTimeoutMs")
    private val HEADER = setOf("appId", "name", "tags")
    /** What [Step.PressKey] can press, as Maestro names it. */
    val KEYS = setOf("enter", "tab", "backspace", "home", "back", "lock", "volume up", "volume down")
    private const val ERASED_BY_DEFAULT = 50
    /** Before a step that only Dockside knows, so that it is a comment to Maestro, which would stop at it. */
    private const val OWN = "# dockside: "

    /** What is not understood: turned into a [Step.Unsupported] with the step's text. */
    private class Unknown : Exception()

    /** A line without its comment, and the number it has in the file. */
    private class Line(val number: Int, val text: String) {
        val indent get() = text.length - text.trimStart().length
    }

    fun read(yaml: String): Flow {
        val lines = yaml.lines().mapIndexed { i, text -> Line(i + 1, uncommented(text.removePrefix(OWN)).trimEnd()) }.filter { it.text.isNotBlank() }
        val divider = lines.indexOfFirst { it.text == "---" }
        val header = if (divider < 0) emptyList() else lines.take(divider)
        val steps = mutableListOf<Step>()
        var appId: String? = null
        for (line in header) {
            // What belongs to a key above it.
            if (line.indent > 0 || line.text.startsWith("-")) continue
            val key = line.text.substringBefore(':').trim()
            if (key == "appId") try {
                appId = scalar(line.text.substringAfter(':'))
            } catch (e: Unknown) {
                steps += Step.Unsupported(line.text, line.number)
            }
            else if (key !in HEADER) steps += Step.Unsupported(key, line.number)
        }
        var item = mutableListOf<Line>()
        fun end() {
            if (item.isNotEmpty()) steps += step(item)
            item = mutableListOf()
        }
        for (line in lines.drop(divider + 1)) {
            if (line.indent == 0) {
                end()
                if (!line.text.startsWith("- ") && line.text != "-") { steps += Step.Unsupported(line.text, line.number); continue }
            } else if (item.isEmpty()) {
                steps += Step.Unsupported(line.text.trim(), line.number)
                continue
            }
            item += line
        }
        end()
        return Flow(appId, steps)
    }

    /** One step from its lines, the first of which starts with "- ". */
    private fun step(lines: List<Line>): Step {
        val first = lines.first().text.removePrefix("-").trim()
        val command = first.substringBefore(':').trim()
        return try {
            // At the command's own indent it would be a second key beside it, not an option of it.
            if (lines.drop(1).any { it.indent <= lines.first().text.indexOf(first) }) throw Unknown()
            step(command, value(first.substringAfter(':', ""), lines.drop(1)))
        } catch (e: Unknown) {
            Step.Unsupported((listOf(first) + lines.drop(1).map { it.text.trim() }).joinToString(" "), lines.first().number)
        }
    }

    private fun step(command: String, value: Any?): Step = when (command) {
        "tapOn", "longPressOn" -> {
            val long = command == "longPressOn"
            if (value is Map<*, *> && "point" in value) Step.TapOn(point = point(options(value, "point").getValue("point")), long = long)
            else selector(value).let { (text, id) -> Step.TapOn(text, id, long = long) }
        }
        "inputText" -> Step.InputText(value as? String ?: options(value, "text")["text"] ?: throw Unknown())
        "eraseText" -> Step.EraseText(when (value) {
            null -> ERASED_BY_DEFAULT
            is String -> whole(value)
            else -> options(value, "charactersToErase")["charactersToErase"]?.let(::whole) ?: ERASED_BY_DEFAULT
        })
        "pressKey" -> Step.PressKey((value as? String)?.takeIf { it.lowercase(Locale.ROOT) in KEYS } ?: throw Unknown())
        "swipe" -> swipe(options(value, "start", "end", "direction", "duration"))
        "back" -> if (value == null) Step.Back else throw Unknown()
        "assertVisible" -> selector(value).let { (text, id) -> Step.AssertVisible(text, id) }
        "assertNotVisible" -> selector(value).let { (text, id) -> Step.AssertNotVisible(text, id) }
        "extendedWaitUntil" -> {
            val map = value as? Map<*, *> ?: throw Unknown()
            val visible = "visible" in map
            if ((map.keys - HARMLESS - setOf("visible", "notVisible", "timeout")).isNotEmpty() || visible == ("notVisible" in map)) throw Unknown()
            val (text, id) = selector(map[if (visible) "visible" else "notVisible"])
            Step.WaitUntil(visible, text, id, (map["timeout"] ?: throw Unknown()).let { whole(it as? String ?: throw Unknown()) })
        }
        "waitForAnimationToEnd" -> Step.WaitForStill(if (value == null) null else options(value, "timeout")["timeout"]?.let(::whole))
        "launchApp" -> when (value) {
            null -> Step.LaunchApp(null)
            is String -> Step.LaunchApp(value)
            // Without stopping it is another command: it only brings the app to the front.
            else -> {
                val arguments = (value as? Map<*, *>)?.get("arguments")
                val o = options((value as? Map<*, *>)?.minus("arguments"), "appId", "stopApp")
                if (o["stopApp"] !in setOf(null, "true")) throw Unknown()
                Step.LaunchApp(o["appId"], if (arguments == null) LaunchArguments.NONE else launchArguments(arguments))
            }
        }
        "assertRequest", "assertNoRequest" -> {
            val absent = command == "assertNoRequest"
            val o = if (value is String) mapOf("url" to value) else options(value, "url", "method", "status", "body", "timeout")
            val query = RequestQuery(o["url"].orEmpty(), o["method"].orEmpty(), o["status"].orEmpty(), o["body"].orEmpty())
            // What is not sent has no status.
            if (query.isEmpty || !RequestQuery.isStatus(query.status) || (absent && "status" in o)) throw Unknown()
            Step.AssertRequest(query, absent, o["timeout"]?.let(::whole))
        }
        "openLink" -> Step.OpenLink(value as? String ?: options(value, "link")["link"] ?: throw Unknown())
        else -> throw Unknown()
    }

    private fun swipe(o: Map<String, String>): Step.Swipe {
        val duration = o["duration"]?.let(::whole)
        val direction = o["direction"]
        if (direction == null) return Step.Swipe(point(o["start"] ?: throw Unknown()), point(o["end"] ?: throw Unknown()), duration)
        if ("start" in o || "end" in o) throw Unknown()
        // Where Maestro starts and ends each.
        return when (direction.uppercase(Locale.ROOT)) {
            "UP" -> Step.Swipe(TouchPoint(0.5, 0.5), TouchPoint(0.5, 0.1), duration)
            "DOWN" -> Step.Swipe(TouchPoint(0.5, 0.2), TouchPoint(0.5, 0.9), duration)
            "LEFT" -> Step.Swipe(TouchPoint(0.9, 0.5), TouchPoint(0.1, 0.5), duration)
            "RIGHT" -> Step.Swipe(TouchPoint(0.1, 0.5), TouchPoint(0.9, 0.5), duration)
            else -> throw Unknown()
        }
    }

    /** The text and the test ID that name an element; a blank one would name them all. */
    private fun selector(value: Any?): Pair<String?, String?> {
        val o = if (value is String) mapOf("text" to value) else options(value, "text", "id")
        if (o.isEmpty() || o.values.any { it.isBlank() }) throw Unknown()
        return o["text"] to o["id"]
    }

    /** [value]'s options, when it has only those of [known]. */
    private fun options(value: Any?, vararg known: String): Map<String, String> {
        val map = value as? Map<*, *> ?: throw Unknown()
        return map.entries.filter { it.key !in HARMLESS }.associate { (k, v) ->
            if (k !in known || v !is String) throw Unknown()
            k as String to v
        }
    }

    private fun launchArguments(value: Any): LaunchArguments = try {
        LaunchArguments((value as? Map<*, *> ?: throw Unknown()).entries.associate { (k, v) -> k as String to (v ?: throw Unknown()) })
    } catch (e: IllegalArgumentException) {
        throw Unknown()
    }

    private fun whole(text: String) = text.toIntOrNull()?.takeIf { it >= 0 } ?: throw Unknown()

    /** `50%,25%`; Maestro also takes pixels, which are another place on every device. */
    private fun point(text: String): TouchPoint {
        val parts = text.split(',').map { it.trim() }
        if (parts.size != 2 || parts.any { !it.endsWith("%") }) throw Unknown()
        val (x, y) = parts.map { it.removeSuffix("%").toDoubleOrNull()?.takeIf { p -> p in 0.0..100.0 } ?: throw Unknown() }
        return TouchPoint(x / 100, y / 100)
    }

    // ---- The YAML itself: scalars, and maps in blocks or in braces ----

    /** What follows a key: a String, a Map, or null for nothing. [inline] is on its line, [below] the lines indented under it. */
    private fun value(inline: String, below: List<Line>, leaf: (String) -> Any = ::scalar): Any? {
        val text = inline.trim()
        if (text.isEmpty()) return if (below.isEmpty()) null else block(below, leaf)
        // A text that goes on under its first line.
        if (below.isNotEmpty()) throw Unknown()
        return if (text.startsWith("{")) braces(text, leaf) else leaf(text)
    }

    private fun block(lines: List<Line>, leaf: (String) -> Any): Map<String, Any?> {
        val indent = lines.first().indent
        val map = linkedMapOf<String, Any?>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.indent != indent) throw Unknown()
            val text = line.text.trim()
            val key = KEY.find(text)?.groupValues?.get(1) ?: throw Unknown()
            var next = i + 1
            while (next < lines.size && lines[next].indent > indent) next++
            if (map.put(key, value(text.substringAfter(':'), lines.subList(i + 1, next), if (key == "arguments") ::typed else leaf)) != null) throw Unknown()
            i = next
        }
        return map
    }

    /** `{text: "Save", id: save}`, also as JSON writes it; not nested. */
    private fun braces(text: String, leaf: (String) -> Any): Map<String, Any?> {
        if (!text.endsWith("}")) throw Unknown()
        val map = linkedMapOf<String, Any?>()
        for (part in outsideQuotes(text.substring(1, text.length - 1), ',')) {
            if (part.isBlank()) continue
            val sides = outsideQuotes(part, ':', limit = 2)
            if (sides.size != 2) throw Unknown()
            val value = sides[1].trim()
            if (value.startsWith("{") || value.startsWith("[")) throw Unknown()
            map[scalar(sides[0])] = leaf(value)
        }
        return map
    }

    /** [text] cut at each [separator] that is not inside quotes, into at most [limit] parts. */
    private fun outsideQuotes(text: String, separator: Char, limit: Int = Int.MAX_VALUE): List<String> {
        val parts = mutableListOf<String>()
        var quote: Char? = null
        var from = 0
        var i = 0
        while (i < text.length && parts.size < limit - 1) {
            val c = text[i]
            when {
                quote == '"' && c == '\\' -> i++
                // Two are one quote, inside single ones.
                quote == '\'' && c == quote && text.getOrNull(i + 1) == quote -> i++
                quote != null -> if (c == quote) quote = null
                // An apostrophe inside a word opens nothing.
                (c == '"' || c == '\'') && text.take(i).trimEnd().lastOrNull() in setOf(null, ',', ':') -> quote = c
                c == separator -> { parts += text.substring(from, i); from = i + 1 }
            }
            i++
        }
        return parts + text.substring(minOf(from, text.length))
    }

    /** A text, whose `${NAME}` is a variable. Any other `${…}` is JavaScript, which only Maestro runs. */
    private fun scalar(raw: String): String = text(raw).also { if ("\${" in it.replace(VARIABLE, "")) throw Unknown() }

    /** A launch argument: only without quotes is it a number, or true or false. */
    private fun typed(raw: String): Any = raw.trim().let { if (it.startsWith("\"") || it.startsWith("'")) scalar(it) else LaunchArguments.typed(scalar(it)) }

    private fun text(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw Unknown()
        if (text.startsWith("\"")) return doubleQuoted(text)
        if (text.startsWith("'")) {
            if (text.length < 2 || !text.endsWith("'")) throw Unknown()
            val inner = text.substring(1, text.length - 1)
            if ("'" in inner.replace("''", "")) throw Unknown()
            return inner.replace("''", "'")
        }
        // Lists, blocks of text, anchors, tags.
        if (text.first() in "[]{}|>&*!%@`,") throw Unknown()
        return text
    }

    private fun doubleQuoted(text: String): String = buildString {
        var i = 1
        while (true) {
            when (val c = text.getOrNull(i++) ?: throw Unknown()) {
                '"' -> if (i == text.length) return@buildString else throw Unknown()
                '\\' -> when (text.getOrNull(i++)) {
                    '"' -> append('"')
                    '\\' -> append('\\')
                    '/' -> append('/')
                    'n' -> append('\n')
                    't' -> append('\t')
                    'u' -> { append((text.drop(i).take(4).takeIf { it.length == 4 }?.toIntOrNull(16) ?: throw Unknown()).toChar()); i += 4 }
                    else -> throw Unknown()
                }
                else -> append(c)
            }
        }
    }

    /** [line] up to a comment: a # at its start or after a space, outside quotes. */
    private fun uncommented(line: String): String {
        var quote: Char? = null
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quote == '"' && c == '\\' -> i++
                quote == '\'' && c == quote && line.getOrNull(i + 1) == quote -> i++
                quote != null -> if (c == quote) quote = null
                c == '#' && (i == 0 || line[i - 1].isWhitespace()) -> return line.take(i)
                (c == '"' || c == '\'') && (i == 0 || line[i - 1] in " \t{,:") -> quote = c
            }
            i++
        }
        return line
    }

    /** A variable, which Maestro is given with `-e NAME=value` and Dockside looks up among the user's secrets. */
    val VARIABLE = Regex("""\$\{([A-Za-z0-9_]+)\}""")

    /** [id] as a regular expression for it alone: Maestro takes an ID for one ("row[1]" matches "row1", "a.b" also "a-b"). */
    fun idPattern(id: String): String = id.replace(Regex("""[\\^$.|?*+()\[\]{}]""")) { "\\" + it.value }

    private val SECRET = Regex("""\{\{\s*secret:([A-Za-z0-9_]+)\s*\}\}""")

    /** [text] with each `{{secret:NAME}}`, as agents and the screen name a secret, as a [VARIABLE], which Maestro can be given. */
    fun withVariables(text: String): String = SECRET.replace(text) { "\${${it.groupValues[1]}}" }

    private val KEY = Regex("""^"?([A-Za-z][A-Za-z0-9._-]*)"?\s*:(?=\s|$)""")

    // ---- Writing ----

    fun write(appId: String?, steps: List<Step>): String = buildString {
        appendLine("# Recorded with Dockside. Run it from the IDE, or with Maestro: maestro test <this file>")
        if (appId == null) appendLine("# The app was not known. For Maestro, write its id below or give it with -e APP_ID=…")
        appendLine("appId: ${appId ?: "\${APP_ID}"}")
        appendLine("---")
        for (step in steps) appendLine(write(step))
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\u000d") + "\""
    private fun percent(p: TouchPoint) = "\"${(p.x * 100).roundToInt()}%,${(p.y * 100).roundToInt()}%\""

    /** `command: "text"`, or the text and ID under it. */
    private fun element(command: String, text: String?, id: String?, indent: String = "") =
        if (id == null) "$command: ${quote(text.orEmpty())}"
        else "$command:" + listOfNotNull("id" to id, text?.let { "text" to it }).joinToString("") { (key, value) -> "\n$indent    $key: ${quote(value)}" }

    private fun request(step: Step.AssertRequest): String {
        val q = step.query
        val parts = listOf("url" to q.url, "method" to q.method, "status" to q.status, "body" to q.body).filter { it.second.isNotBlank() }.map { (key, value) -> "\"$key\": ${quote(value)}" }
        return (if (step.absent) "assertNoRequest" else "assertRequest") + ": {" + (parts + listOfNotNull(step.timeoutMs?.let { "\"timeout\": $it" })).joinToString(", ") + "}"
    }

    fun write(step: Step): String = (if (step is Step.AssertRequest) OWN else "") + "- " + when (step) {
        is Step.TapOn -> (if (step.long) "longPressOn" else "tapOn").let { command ->
            if (step.point != null) "$command:\n    point: ${percent(step.point)}" else element(command, step.text, step.id)
        }
        is Step.InputText -> "inputText: ${quote(step.text)}"
        is Step.EraseText -> "eraseText: ${step.count}"
        is Step.PressKey -> "pressKey: ${step.key}"
        is Step.Swipe -> "swipe:\n    start: ${percent(step.start)}\n    end: ${percent(step.end)}" + step.durationMs?.let { "\n    duration: $it" }.orEmpty()
        Step.Back -> "back"
        is Step.AssertVisible -> element("assertVisible", step.text, step.id)
        is Step.AssertNotVisible -> element("assertNotVisible", step.text, step.id)
        is Step.WaitUntil -> "extendedWaitUntil:\n    ${element(if (step.visible) "visible" else "notVisible", step.text, step.id, "    ")}\n    timeout: ${step.timeoutMs}"
        is Step.WaitForStill -> "waitForAnimationToEnd" + step.timeoutMs?.let { ":\n    timeout: $it" }.orEmpty()
        is Step.LaunchApp -> if (step.arguments.values.isEmpty()) "launchApp" + step.appId?.let { ": ${quote(it)}" }.orEmpty() else {
            "launchApp:" + step.appId?.let { "\n    appId: ${quote(it)}" }.orEmpty() + "\n    arguments:" +
                step.arguments.values.entries.joinToString("") { (k, v) -> "\n      $k: ${if (v is String) quote(v) else v}" }
        }
        is Step.OpenLink -> "openLink: ${quote(step.link)}"
        is Step.AssertRequest -> request(step)
        is Step.Unsupported -> step.text
    }

    /** [step] on one line, for a log: with the names of an app's arguments, whose values may be a password. */
    fun line(step: Step): String = if (step is Step.LaunchApp && step.arguments.values.isNotEmpty()) {
        "launchApp" + step.appId?.let { ": ${quote(it)}" }.orEmpty() + " with ${step.arguments.values.keys.joinToString()}"
    } else write(step).lines().joinToString(" ") { it.trim() }.removePrefix(OWN).removePrefix("- ")
}
