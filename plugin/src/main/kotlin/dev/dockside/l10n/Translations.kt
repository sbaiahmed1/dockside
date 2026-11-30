package dev.dockside.l10n

import java.io.File
import java.util.Locale

/**
 * The app's translation files, read without running it: JSON catalogs (i18next, react-intl,
 * i18n-js…: `locales/fr.json` or `locales/fr/common.json`), catalogs written in TypeScript or
 * JavaScript (one object per language: `{ en: {…}, fr: {…} }`), iOS `.lproj/*.strings` and Android
 * `values-*/strings.xml`. Each catalog lists its languages side by side; the checks find keys missing
 * in a language, empty values, values left as in the source language, placeholders that differ, and
 * keys no code uses. Edits are computed as text changes, so they keep the file's own formatting.
 */
object Translations {
    enum class Format(val label: String) {
        JSON("JSON"),
        CODE("TypeScript / JavaScript"),
        APPLE("iOS .strings"),
        ANDROID("Android strings.xml"),
    }

    /** A value written as text, or as code (a function, a concatenation…) shown as it is written. */
    enum class Kind { TEXT, CODE }

    /** [start]..[end]: the value's source in the file (the literal with its quotes, or the code). */
    data class Entry(val key: String, val value: String, val kind: Kind, val start: Int, val end: Int, val line: Int, val quote: Char = '"')

    /** An object of a JSON or code catalog: where it opens and closes, for keys added to it. */
    data class Obj(val open: Int, val close: Int)

    /** One language of a catalog. [objects]: the nested objects by key path ("" is the language's own). */
    data class Language(
        val code: String,
        val file: File,
        val entries: Map<String, Entry>,
        val line: Int,
        val objects: Map<String, Obj> = emptyMap(),
        /** Keys a translator must not translate (Android translatable="false"). */
        val untranslatable: Set<String> = emptySet(),
    )

    data class Catalog(val id: String, val name: String, val format: Format, val languages: List<Language>, val source: String) {
        val sourceLanguage: Language? get() = languages.firstOrNull { it.code == source }

        /** The source language's keys in its order, then the keys only other languages have. */
        val keys: List<String> by lazy {
            val out = LinkedHashSet<String>()
            sourceLanguage?.entries?.keys?.let(out::addAll)
            languages.forEach { out.addAll(it.entries.keys) }
            out.toList()
        }

        fun language(code: String) = languages.firstOrNull { it.code == code }
        val files: List<File> get() = languages.map { it.file }.distinct()
    }

    enum class Problem(val label: String) {
        MISSING("missing"),
        EMPTY("empty"),
        SAME_AS_SOURCE("same as the source"),
        PLACEHOLDERS("placeholders differ"),
        NOT_IN_SOURCE("not in the source language"),
    }

    /* Discovery -------------------------------------------------------------------------------- */

    private val SKIPPED_DIRS = setOf(
        "node_modules", "Pods", "build", ".git", ".expo", ".dockside", "dist", "DerivedData", ".gradle", "vendor",
        ".idea", ".yarn", "coverage", "web-build", ".next", "__tests__", "__mocks__", ".maestro",
    )
    private val CODE_EXTENSIONS = setOf("ts", "tsx", "js", "jsx", "mjs", "cjs")
    private val CATALOG_DIRS = setOf("locales", "locale", "i18n", "l10n", "translations", "lang", "langs", "languages", "messages")
    private val ISO = Locale.getISOLanguages().toSet()

    /** A language tag such as fr, pt-BR, pt_BR, zh-Hans or sr-Latn-RS. */
    fun isLanguage(tag: String): Boolean {
        val m = Regex("^([a-z]{2,3})(?:[-_]([A-Za-z]{4}))?(?:[-_]([A-Z]{2}|[0-9]{3}))?$").find(tag) ?: return false
        return m.groupValues[1] in ISO
    }

    private fun walk(root: File): Sequence<File> = root.walkTopDown()
        .onEnter { it == root || (it.name !in SKIPPED_DIRS && !it.name.startsWith(".")) }
        .filter { it.isFile }

    /** Every catalog of the project at [root]. [read] gives a file's current text (an editor's, unsaved). */
    fun scan(root: File, read: (File) -> String = { it.readText() }): List<Catalog> {
        val files = walk(root).toList()
        val out = mutableListOf<Catalog>()
        out += jsonCatalogs(root, files.filter { it.extension == "json" }, read)
        files.filter { it.extension in CODE_EXTENSIONS && it.length() < 2_000_000 && !isTest(it) }.forEach { f ->
            val text = runCatching { read(f) }.getOrNull() ?: return@forEach
            if (!LANGUAGE_OBJECT.containsMatchIn(text)) return@forEach
            out += codeCatalogs(root, f, text)
        }
        out += appleCatalogs(root, files.filter { it.extension == "strings" && it.parentFile.name.endsWith(".lproj") }, read)
        out += androidCatalogs(root, files.filter { it.name == "strings.xml" && it.parentFile.name.startsWith("values") && it.parentFile.parentFile.name == "res" }, read)
        return out.sortedBy { it.name.lowercase() }
    }

    private fun isTest(f: File) = Regex("""\.(test|spec|stories)\.[jt]sx?$""").containsMatchIn(f.name)

    private fun sourceOf(codes: Collection<String>, sizes: Map<String, Int>): String =
        codes.firstOrNull { it == "en" } ?: codes.firstOrNull { it.startsWith("en-") || it.startsWith("en_") }
            ?: codes.firstOrNull { it == "default" || it == "Base" } ?: sizes.maxByOrNull { it.value }?.key ?: codes.first()

    private fun rel(root: File, f: File) = f.relativeTo(root).path.replace(File.separatorChar, '/')

    /* JSON ---- */

    private fun jsonCatalogs(root: File, files: List<File>, read: (File) -> String): List<Catalog> {
        // locales/fr.json → group "locales"; locales/fr/common.json → group "locales/*/common.json".
        data class Candidate(val group: String, val name: String, val lang: String, val file: File)
        val candidates = files.mapNotNull { f ->
            val base = f.nameWithoutExtension
            when {
                isLanguage(base) -> Candidate(f.parentFile.path, rel(root, f.parentFile) + "/*.json", base, f)
                isLanguage(f.parentFile.name) -> Candidate(f.parentFile.parentFile.path + "|" + f.name, rel(root, f.parentFile.parentFile) + "/*/" + f.name, f.parentFile.name, f)
                else -> null
            }
        }
        return candidates.groupBy { it.group }.mapNotNull { (group, members) ->
            val dirName = File(group.substringBefore('|')).name.lowercase()
            if (members.size < 2 && dirName !in CATALOG_DIRS) return@mapNotNull null
            val languages = members.mapNotNull { c ->
                val text = runCatching { read(c.file) }.getOrNull() ?: return@mapNotNull null
                val open = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 && text[it] == '{' } ?: return@mapNotNull null
                val parsed = runCatching { ObjectReader(text, json = true).read(open) }.getOrNull() ?: return@mapNotNull null
                // Mostly text: other JSON files named like a language (fr.json of something else) are left out.
                if (parsed.entries.isEmpty() || parsed.entries.values.count { it.kind == Kind.TEXT } * 10 < parsed.entries.size * 7) return@mapNotNull null
                Language(c.lang, c.file, parsed.entries, 1, parsed.objects)
            }.sortedBy { it.code }
            if (languages.size < 2 && dirName !in CATALOG_DIRS) return@mapNotNull null
            if (languages.isEmpty()) return@mapNotNull null
            val src = sourceOf(languages.map { it.code }, languages.associate { it.code to it.entries.size })
            Catalog("json:$group", members.first().name, Format.JSON, languages.sortedWith(sourceFirst(src)), src)
        }
    }

    private fun sourceFirst(source: String) = compareBy<Language>({ it.code != source }, { it.code })

    /* Code ---- */

    /** `en: {` or `'pt-BR': {`: a property named like a language whose value is an object. */
    private val LANGUAGE_OBJECT = Regex("""(?<![\w$.])(['"]?)([a-z]{2,3}(?:[-_][A-Za-z]{2,4}){0,2})\1\s*:\s*\{""")

    private fun codeCatalogs(root: File, file: File, text: String): List<Catalog> {
        val parents = Lexer(text).braceParents()
        data class Found(val parent: Int, val code: String, val open: Int)
        val found = LANGUAGE_OBJECT.findAll(text).mapNotNull { m ->
            val code = m.groupValues[2]
            if (!isLanguage(code)) return@mapNotNull null
            val open = m.range.last
            val parent = parents[open] ?: return@mapNotNull null
            // Skipped inside strings and comments (no brace was recorded there) and in type declarations.
            if (parent < 0) return@mapNotNull null
            Found(parent, code, open)
        }.toList()
        return found.groupBy { it.parent }.filter { (_, langs) ->
            val codes = langs.map { it.code }.distinct()
            codes.size >= 2 && codes.any { it.take(2) in COMMON }
        }.mapNotNull { (parent, langs) ->
            if (isTypeContext(text, parent)) return@mapNotNull null
            val languages = langs.distinctBy { it.code }.mapNotNull { f ->
                val parsed = runCatching { ObjectReader(text, json = false).read(f.open) }.getOrNull() ?: return@mapNotNull null
                if (parsed.entries.isEmpty()) return@mapNotNull null
                Language(f.code, file, parsed.entries, lineAt(text, f.open), parsed.objects)
            }
            // Mostly text (or functions making text): not objects of settings that happen to be keyed by language.
            val all = languages.flatMap { it.entries.values }
            val textLike = all.count { it.kind == Kind.TEXT || "=>" in it.value || it.value.startsWith("function") }
            if (languages.size < 2 || textLike * 2 < all.size) return@mapNotNull null
            val src = sourceOf(languages.map { it.code }, languages.associate { it.code to it.entries.size })
            val name = nameBefore(text, parent) ?: "${file.name}:${lineAt(text, parent)}"
            Catalog("code:${file.path}:$name", "$name  (${rel(root, file)})", Format.CODE, languages.sortedWith(sourceFirst(src)), src)
        }
    }

    /** `type Strings = {` or `interface Strings {`: a type, not a catalog. */
    private fun isTypeContext(text: String, brace: Int): Boolean {
        val before = text.substring(maxOf(0, brace - 200), brace)
        return Regex("""(?:^|[;}\n])\s*(?:export\s+)?(?:declare\s+)?(?:type\s+[\w$]+(?:<[^>]*>)?\s*=|interface\s+[\w$]+(?:<[^>]*>)?(?:\s+extends\s+[\w$.<>, ]+)?)\s*$""").containsMatchIn(before)
    }

    /** Languages common enough that a group of language-named objects with one of them is a catalog. */
    private val COMMON = setOf("en", "fr", "de", "es", "it", "pt", "nl", "sv", "da", "nb", "no", "fi", "pl", "cs", "ru", "uk", "tr", "ar", "he", "hi", "ja", "ko", "zh", "th", "vi", "el", "ro", "hu", "ca")

    /** The variable or property the catalog object is assigned to: `const strings = defineStrings({`. */
    private fun nameBefore(text: String, brace: Int): String? {
        val before = text.substring(maxOf(0, brace - 300), brace)
        Regex("""(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]+)?=\s*(?:[\w$.]+\s*(?:<[^>]*>)?\s*\(\s*)?$""").find(before)?.let { return it.groupValues[1] }
        Regex("""([A-Za-z_$][\w$]*)['"]?\s*:\s*(?:[\w$.]+\s*\(\s*)?$""").find(before)?.let { return it.groupValues[1] }
        if (Regex("""export\s+default\s+(?:[\w$.]+\s*\(\s*)?$""").containsMatchIn(before)) return "default"
        return null
    }

    /* Apple ---- */

    private fun appleCatalogs(root: File, files: List<File>, read: (File) -> String): List<Catalog> =
        files.groupBy { it.parentFile.parentFile.path + "|" + it.name }.mapNotNull { (group, members) ->
            val languages = members.mapNotNull { f ->
                val code = f.parentFile.name.removeSuffix(".lproj")
                if (code != "Base" && !isLanguage(code)) return@mapNotNull null
                val text = runCatching { read(f) }.getOrNull() ?: return@mapNotNull null
                Language(code, f, parseStrings(text), 1)
            }
            if (languages.size < 2) return@mapNotNull null
            val src = sourceOf(languages.map { it.code }, languages.associate { it.code to it.entries.size })
            val dir = File(group.substringBefore('|'))
            Catalog("apple:$group", rel(root, dir) + "/*.lproj/" + members.first().name, Format.APPLE, languages.sortedWith(sourceFirst(src)), src)
        }

    /** `"key" = "value";` lines of a .strings file, comments skipped. */
    fun parseStrings(text: String): Map<String, Entry> {
        val out = LinkedHashMap<String, Entry>()
        val lexer = Lexer(text)
        var i = 0
        while (i < text.length) {
            i = lexer.skipSpace(i)
            if (i >= text.length) break
            val (key, keyEnd) = when {
                text[i] == '"' -> lexer.stringEnd(i).let { end -> unescape(text.substring(i + 1, end - 1)) to end }
                text[i].isLetterOrDigit() || text[i] == '_' -> {
                    var j = i
                    while (j < text.length && (text[j].isLetterOrDigit() || text[j] in "_.-")) j++
                    text.substring(i, j) to j
                }
                else -> { i++; continue }
            }
            var j = lexer.skipSpace(keyEnd)
            if (j >= text.length || text[j] != '=') { i = j + 1; continue }
            j = lexer.skipSpace(j + 1)
            if (j >= text.length || text[j] != '"') { i = j + 1; continue }
            val end = lexer.stringEnd(j)
            out[key] = Entry(key, unescape(text.substring(j + 1, end - 1)), Kind.TEXT, j, end, lineAt(text, j))
            i = end
        }
        return out
    }

    /* Android ---- */

    private fun androidLanguage(dir: String): String? {
        if (dir == "values") return "default"
        val q = dir.removePrefix("values-")
        Regex("^b\\+([a-z]{2,3})((?:\\+[A-Za-z0-9]+)*)$").find(q)?.let { m ->
            val tag = m.groupValues[1] + m.groupValues[2].replace('+', '-')
            return tag.takeIf { isLanguage(it) || isLanguage(m.groupValues[1]) }
        }
        val m = Regex("^([a-z]{2,3})(?:-r([A-Z]{2}))?$").find(q) ?: return null
        if (m.groupValues[1] !in ISO) return null
        return m.groupValues[1] + (m.groupValues[2].takeIf { it.isNotEmpty() }?.let { "-$it" } ?: "")
    }

    private fun androidCatalogs(root: File, files: List<File>, read: (File) -> String): List<Catalog> =
        files.groupBy { it.parentFile.parentFile.path }.mapNotNull { (res, members) ->
            val languages = members.mapNotNull { f ->
                val code = androidLanguage(f.parentFile.name) ?: return@mapNotNull null
                val text = runCatching { read(f) }.getOrNull() ?: return@mapNotNull null
                val (entries, fixed) = parseAndroid(text)
                Language(code, f, entries, 1, untranslatable = fixed)
            }
            if (languages.size < 2) return@mapNotNull null
            val src = sourceOf(languages.map { it.code }, languages.associate { it.code to it.entries.size })
            Catalog("android:$res", rel(root, File(res)) + "/values*/strings.xml", Format.ANDROID, languages.sortedWith(sourceFirst(src)), src)
        }

    private val ANDROID_STRING = Regex("""<string\s+([^>]*?)(/>|>(.*?)</string>)""", RegexOption.DOT_MATCHES_ALL)

    /** The `<string>` values (start..end: the text between the tags) and the keys marked translatable="false". */
    fun parseAndroid(text: String): Pair<Map<String, Entry>, Set<String>> {
        val out = LinkedHashMap<String, Entry>()
        val fixed = mutableSetOf<String>()
        for (m in ANDROID_STRING.findAll(text)) {
            if (isInXmlComment(text, m.range.first)) continue
            val attrs = m.groupValues[1]
            val name = Regex("""\bname\s*=\s*"([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: continue
            if (Regex("""\btranslatable\s*=\s*"false"""").containsMatchIn(attrs)) fixed += name
            val inner = m.groups[3]
            val (start, end) = if (inner != null) inner.range.first to inner.range.last + 1 else m.range.last + 1 to m.range.last + 1
            out[name] = Entry(name, androidUnescape(inner?.value ?: ""), Kind.TEXT, start, end, lineAt(text, m.range.first))
        }
        return out to fixed
    }

    private fun isInXmlComment(text: String, at: Int): Boolean {
        val open = text.lastIndexOf("<!--", at)
        return open >= 0 && text.lastIndexOf("-->", at).let { it < open }
    }

    fun androidUnescape(raw: String): String {
        if (raw.startsWith("<![CDATA[") && raw.endsWith("]]>")) return raw.removePrefix("<![CDATA[").removeSuffix("]]>")
        val s = raw.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
        val trimmed = if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else s
        val b = StringBuilder()
        var i = 0
        while (i < trimmed.length) {
            val c = trimmed[i]
            if (c == '\\' && i + 1 < trimmed.length) {
                when (val n = trimmed[i + 1]) {
                    'n' -> b.append('\n')
                    't' -> b.append('\t')
                    'u' -> if (i + 5 < trimmed.length) { b.append(trimmed.substring(i + 2, i + 6).toIntOrNull(16)?.toChar() ?: 'u'); i += 4 } else b.append('u')
                    else -> b.append(n)
                }
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }

    fun androidEscape(value: String): String {
        val b = StringBuilder()
        value.forEachIndexed { i, c ->
            when {
                c == '&' -> b.append("&amp;")
                c == '<' -> b.append("&lt;")
                c == '>' -> b.append("&gt;")
                c == '\'' -> b.append("\\'")
                c == '"' -> b.append("\\\"")
                c == '\\' -> b.append("\\\\")
                c == '\n' -> b.append("\\n")
                c == '\t' -> b.append("\\t")
                i == 0 && (c == '@' || c == '?') -> b.append('\\').append(c)
                else -> b.append(c)
            }
        }
        return b.toString()
    }

    /* Checks ----------------------------------------------------------------------------------- */

    private val PLACEHOLDER = Regex("""\{\{\s*[-\w.]+\s*(?:,[^}]*)?\}\}|\{\s*[A-Za-z_][\w.]*\s*(?:,[^{}]*(?:\{[^{}]*\}[^{}]*)*)?\}|%(?:\d+\$)?[-+ #0]*\d*(?:\.\d+)?(?:l|ll|h)?[@dDuUxXoOfFeEgGcCsSp]|\$\{[^}]*\}""")

    /** Placeholders of a text, normalized: `{{name}}`, `{name}`, `{count, plural, …}` → its name, `%1$s`, `%@`. */
    fun placeholders(text: String): List<String> = PLACEHOLDER.findAll(text).map { m ->
        val v = m.value
        when {
            v.startsWith("{{") -> "{{" + v.removePrefix("{{").removeSuffix("}}").substringBefore(',').trim() + "}}"
            v.startsWith("{") -> "{" + v.removePrefix("{").substringBefore(',').substringBefore('}').trim() + "}"
            v.startsWith("%") -> v.replace(Regex("[-+ #0]*\\d*(?:\\.\\d+)?(?:l|ll|h)?(?=[@dDuUxXoOfFeEgGcCsSp]$)"), "").replace("%@", "%s").let { if (it.matches(Regex("%[dDuU]"))) "%d" else it }
            else -> v
        }
    }.sorted().toList()

    /** What is wrong with [key] in [code], or null. */
    fun problem(catalog: Catalog, key: String, code: String): Problem? {
        val language = catalog.language(code) ?: return null
        val source = catalog.sourceLanguage
        if (source?.untranslatable?.contains(key) == true && code != catalog.source) return null
        val entry = language.entries[key]
        val sourceEntry = source?.entries?.get(key)
        if (entry == null) return if (code == catalog.source || sourceEntry != null) Problem.MISSING else null
        if (code != catalog.source && sourceEntry == null && source != null) return Problem.NOT_IN_SOURCE
        if (entry.kind == Kind.TEXT && entry.value.isBlank()) return Problem.EMPTY
        if (code == catalog.source || sourceEntry == null || entry.kind != Kind.TEXT || sourceEntry.kind != Kind.TEXT) return null
        if (placeholders(entry.value) != placeholders(sourceEntry.value)) return Problem.PLACEHOLDERS
        val sameLanguage = catalog.source !in setOf("default", "Base") && code.take(2) == catalog.source.take(2)
        if (!sameLanguage && entry.value == sourceEntry.value && entry.value.count { it.isLetter() } > 1 && !isName(catalog, key, entry.value)) return Problem.SAME_AS_SOURCE
        return null
    }

    /**
     * Text that stays the same on purpose: an acronym ("OK", "API"), or one word written the same in
     * every language of a catalog with three or more (a name: "Diana").
     */
    private fun isName(catalog: Catalog, key: String, text: String): Boolean =
        text.none { it.isLowerCase() } ||
            (!text.trim().contains(' ') && catalog.languages.size >= 3 && catalog.languages.all { it.entries[key]?.value == text })

    data class Summary(val keys: Int, val problems: Map<Problem, Int>, val unused: Int)

    fun summary(catalog: Catalog, unused: Set<String>): Summary {
        val counts = mutableMapOf<Problem, Int>()
        for (key in catalog.keys) for (l in catalog.languages) problem(catalog, key, l.code)?.let { counts.merge(it, 1, Int::plus) }
        return Summary(catalog.keys.size, counts, unused.size)
    }

    /* Usage -------------------------------------------------------------------------------------- */

    /**
     * What the app's code refers to: string literals (`t('home.title')`), properties (`strings.title`)
     * and keys built at run time from a template (`` t(`status.${s}`) ``, `` strings[`${kind}Line${n}`] ``).
     */
    class Usage(val strings: Set<String>, val properties: Set<String>, val patterns: List<Regex>) {
        fun uses(catalog: Catalog, key: String): Boolean {
            val base = key.replace(Regex("_(zero|one|two|few|many|other|plural)$"), "")
            val last = base.substringAfterLast('.')
            return when (catalog.format) {
                Format.JSON -> base in strings || patterns.any { it.matches(base) }
                Format.CODE -> last in properties || base in strings || patterns.any { it.matches(base) || it.matches(last) }
                // Native strings are used by native code and the manifest: not checked.
                else -> true
            }
        }
    }

    fun usage(root: File, catalogs: List<Catalog>, read: (File) -> String = { it.readText() }): Usage {
        val catalogFiles = catalogs.flatMap { it.files }.map { it.path }.toSet()
        val strings = HashSet<String>()
        val properties = HashSet<String>()
        val templates = HashSet<String>()
        val literal = Regex("""(['"`])((?:(?!\1)[^\\\n]|\\.){1,300})\1""")
        val property = Regex("""(?:\?\.|\.)([A-Za-z_$][\w$]*)|\[\s*['"]([^'"]+)['"]\s*\]""")
        val template = Regex("""`([^`\n]{1,160})`""")
        walk(root).filter { it.extension in CODE_EXTENSIONS && it.path !in catalogFiles && it.length() < 2_000_000 }.forEach { f ->
            val text = runCatching { read(f) }.getOrNull() ?: return@forEach
            literal.findAll(text).forEach { strings += it.groupValues[2] }
            property.findAll(text).forEach { m -> properties += m.groupValues[1].ifEmpty { m.groupValues[2] } }
            template.findAll(text).forEach { m ->
                val t = m.groupValues[1]
                if ("\${" !in t) return@forEach
                val parts = t.split(Regex("""\$\{[^}]*\}"""))
                val static = parts.joinToString("")
                // Only templates that look like keys (no spaces), with enough fixed text to mean something.
                if (static.length >= 3 && Regex("""^[\w.:-]*$""").matches(static)) templates += parts.joinToString("\u0000") { it.substringAfter(':') }
            }
        }
        val patterns = templates.map { t -> Regex(t.split('\u0000').joinToString(".+") { Regex.escape(it) }) }
        // `ns:key` → key too.
        strings.toList().forEach { s -> if (':' in s) strings += s.substringAfter(':') }
        return Usage(strings, properties, patterns)
    }

    /** The keys of [catalog] that no code uses. */
    fun unused(catalog: Catalog, usage: Usage): Set<String> = catalog.keys.filterNot { usage.uses(catalog, it) }.toSet()

    /* Screen ------------------------------------------------------------------------------------- */

    data class ScreenMatch(val catalog: Catalog, val key: String, val language: String, val text: String)

    /** The catalog entries whose text is on the screen (placeholders match any text). */
    fun onScreen(catalogs: List<Catalog>, texts: List<String>): List<ScreenMatch> {
        val wanted = texts.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val out = mutableListOf<ScreenMatch>()
        for (c in catalogs) for (l in c.languages) for ((key, e) in l.entries) {
            if (e.kind != Kind.TEXT || e.value.isBlank()) continue
            val value = e.value.trim()
            val hit = if (value in wanted) value else {
                val holes = placeholders(value)
                if (holes.isEmpty()) null else {
                    val pattern = PLACEHOLDER.split(value).joinToString("(.+?)") { Regex.escape(it) }
                    val r = Regex("^$pattern$", RegexOption.DOT_MATCHES_ALL)
                    wanted.firstOrNull { r.matches(it) }
                }
            }
            if (hit != null) out += ScreenMatch(c, key, l.code, hit)
        }
        return out
    }

    /* Edits -------------------------------------------------------------------------------------- */

    /** Replace [length] characters at [offset] of [file] with [text]. */
    data class Edit(val file: File, val offset: Int, val length: Int, val text: String)

    /**
     * The change that sets [key] to [value] in [code]: the existing value replaced, or the key added
     * (after the key that precedes it in the source language when there is one). [raw]: [value] is
     * code, written as it is (catalogs in code only).
     */
    fun setValue(catalog: Catalog, code: String, key: String, value: String, fileText: String, raw: Boolean = false): Edit {
        val language = catalog.language(code) ?: error("No $code in ${catalog.name}")
        val existing = language.entries[key]
        return when (catalog.format) {
            Format.JSON, Format.CODE -> {
                val json = catalog.format == Format.JSON
                val quote = existing?.takeIf { it.kind == Kind.TEXT }?.quote ?: if (json) '"' else preferredQuote(language)
                val literal = if (raw && !json) value else quoted(value, quote)
                if (existing != null) Edit(language.file, existing.start, existing.end - existing.start, literal)
                else insertKey(catalog, language, key, literal, fileText, json, quote)
            }
            Format.APPLE -> {
                val literal = quoted(value, '"')
                if (existing != null) Edit(language.file, existing.start, existing.end - existing.start, literal)
                else {
                    val prefix = if (fileText.isEmpty() || fileText.endsWith("\n")) "" else "\n"
                    Edit(language.file, fileText.length, 0, "$prefix${quoted(key, '"')} = $literal;\n")
                }
            }
            Format.ANDROID -> {
                val escaped = androidEscape(value)
                if (existing != null) {
                    // <string name="k"/> → <string name="k">value</string>
                    val selfClosing = existing.start == existing.end && fileText.substring(0, existing.start).endsWith("/>")
                    if (selfClosing) Edit(language.file, existing.start - 2, 2, ">$escaped</string>")
                    else Edit(language.file, existing.start, existing.end - existing.start, escaped)
                } else {
                    val close = fileText.lastIndexOf("</resources>").takeIf { it >= 0 } ?: error("No </resources> in ${language.file.name}")
                    val lineStart = fileText.lastIndexOf('\n', close - 1) + 1
                    val at = if (fileText.substring(lineStart, close).isBlank()) lineStart else close
                    val indent = Regex("""\n([ \t]+)<string""").find(fileText)?.groupValues?.get(1) ?: "    "
                    Edit(language.file, at, 0, "$indent<string name=\"${key.replace("\"", "&quot;")}\">$escaped</string>\n")
                }
            }
        }
    }

    private fun preferredQuote(language: Language): Char =
        language.entries.values.filter { it.kind == Kind.TEXT }.groupingBy { it.quote }.eachCount().maxByOrNull { it.value }?.key ?: '\''

    fun quoted(value: String, quote: Char): String {
        val b = StringBuilder().append(quote)
        for (c in value) when (c) {
            quote -> b.append('\\').append(c)
            '$' -> if (quote == '`') b.append("\\$") else b.append(c)
            '\\' -> b.append("\\\\")
            '\n' -> b.append("\\n")
            '\r' -> b.append("\\r")
            '\t' -> b.append("\\t")
            else -> if (c < ' ') b.append("\\u%04x".format(c.code)) else b.append(c)
        }
        return b.append(quote).toString()
    }

    private fun propertyName(name: String, json: Boolean, quote: Char) =
        if (!json && Regex("^[A-Za-z_$][\\w$]*$").matches(name)) name else quoted(name, if (json) '"' else quote)

    private fun insertKey(catalog: Catalog, language: Language, key: String, literal: String, text: String, json: Boolean, quote: Char): Edit {
        // The deepest object of the key's path that exists; the rest is written as nested objects.
        val parts = key.split('.')
        var depth = parts.size - 1
        while (depth > 0 && parts.take(depth).joinToString(".") !in language.objects) depth--
        val parentPath = parts.take(depth).joinToString(".")
        val parent = language.objects[parentPath] ?: language.objects[""] ?: error("No object for ${language.code}")
        val rest = parts.drop(depth)
        fun nested(level: Int, indent: String, step: String): String =
            if (level == rest.size - 1) "${propertyName(rest[level], json, quote)}: $literal"
            else "${propertyName(rest[level], json, quote)}: {\n$indent$step${nested(level + 1, indent + step, step)}\n$indent}"

        // After the nearest key before it (in the source's order) that this language has, in the same object.
        val before = catalog.sourceLanguage?.entries?.keys?.toList()?.let { order ->
            val at = order.indexOf(key)
            if (at <= 0) null else order.subList(0, at).asReversed().firstOrNull { k ->
                language.entries[k] != null && k.substringBeforeLast('.', "") == parentPath
            }
        }?.let { language.entries[it] }
        val lexer = Lexer(text)
        if (before != null) {
            val indent = lineIndentOfKey(text, before)
            val step = indentStep(text, indent)
            val next = lexer.skipSpace(before.end)
            return if (next < text.length && text[next] == ',') Edit(language.file, next + 1, 0, "\n$indent${nested(0, indent, step)},")
            else Edit(language.file, before.end, 0, ",\n$indent${nested(0, indent, step)}")
        }
        // At the end of the object.
        val close = parent.close
        var last = close - 1
        while (last > parent.open && (text[last].isWhitespace())) last--
        val closeIndent = indentOf(text, close)
        val firstProp = lexer.skipSpace(parent.open + 1)
        val indent = if (firstProp < close) indentOf(text, firstProp).takeIf { lineStartsAt(text, firstProp) } ?: (closeIndent + "  ") else closeIndent + "  "
        val step = indentStep(text, indent)
        return when (text[last]) {
            '{' -> Edit(language.file, parent.open + 1, close - parent.open - 1, "\n$indent${nested(0, indent, step)}\n$closeIndent")
            ',' -> Edit(language.file, last + 1, 0, "\n$indent${nested(0, indent, step)},")
            else -> Edit(language.file, last + 1, 0, ",\n$indent${nested(0, indent, step)}")
        }
    }

    /** The indentation of the line holding the key of [entry]. */
    private fun lineIndentOfKey(text: String, entry: Entry): String {
        val lineStart = text.lastIndexOf('\n', entry.start - 1) + 1
        return text.substring(lineStart).takeWhile { it == ' ' || it == '\t' }
    }

    private fun indentOf(text: String, at: Int): String {
        val lineStart = text.lastIndexOf('\n', at - 1) + 1
        return text.substring(lineStart, at).takeWhile { it == ' ' || it == '\t' }
    }

    private fun lineStartsAt(text: String, at: Int): Boolean = text.substring(text.lastIndexOf('\n', at - 1) + 1, at).isBlank()

    private fun indentStep(text: String, indent: String): String = if (indent.startsWith("\t")) "\t" else
        Regex("\n( +)\\S").findAll(text).map { it.groupValues[1].length }.filter { it > 0 }.minOrNull()?.let { " ".repeat(it) } ?: "  "

    /** [text] with [edit] applied. */
    fun apply(text: String, edit: Edit): String = text.substring(0, edit.offset) + edit.text + text.substring(edit.offset + edit.length)

    /* Reading ------------------------------------------------------------------------------------ */

    fun lineAt(text: String, offset: Int): Int {
        var line = 1
        for (i in 0 until minOf(offset, text.length)) if (text[i] == '\n') line++
        return line
    }

    fun unescape(s: String): String {
        if ('\\' !in s) return s
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) { b.append(c); i++; continue }
            val n = s[i + 1]
            i += 2
            when (n) {
                'n' -> b.append('\n')
                't' -> b.append('\t')
                'r' -> b.append('\r')
                'b' -> b.append('\b')
                'f' -> b.append('\u000c')
                'v' -> b.append('\u000b')
                '0' -> b.append('\u0000')
                '\n' -> {}
                'u', 'U' -> {
                    if (i < s.length && s[i] == '{') {
                        val end = s.indexOf('}', i)
                        if (end > 0) { s.substring(i + 1, end).toIntOrNull(16)?.let { b.appendCodePoint(it) }; i = end + 1 }
                    } else {
                        val len = if (n == 'U' && i + 8 <= s.length && s.substring(i, i + 8).all { it.isLetterOrDigit() }) 8 else 4
                        s.substring(i, minOf(s.length, i + len)).toIntOrNull(16)?.let { b.appendCodePoint(it); i += len } ?: b.append(n)
                    }
                }
                'x' -> { s.substring(i, minOf(s.length, i + 2)).toIntOrNull(16)?.let { b.append(it.toChar()); i += 2 } ?: b.append(n) }
                else -> b.append(n)
            }
        }
        return b.toString()
    }

    /** A JavaScript / JSON object literal: its properties as entries (nested objects flattened as a.b). */
    class ObjectReader(private val text: String, private val json: Boolean) {
        private val lexer = Lexer(text)
        val entries = LinkedHashMap<String, Entry>()
        val objects = LinkedHashMap<String, Obj>()

        fun read(open: Int): ObjectReader {
            readObject(open, "")
            return this
        }

        private fun readObject(open: Int, prefix: String): Int {
            require(text[open] == '{')
            var i = open + 1
            while (true) {
                i = lexer.skipSpace(i)
                if (i >= text.length) error("Unclosed object")
                when (text[i]) {
                    '}' -> { objects[prefix] = Obj(open, i); return i + 1 }
                    ',' -> { i++; continue }
                }
                // Spread, computed keys, methods, shorthand: skipped.
                if (text.startsWith("...", i) || text[i] == '[') { i = lexer.valueEnd(i); continue }
                val keyStart = i
                val key: String
                when (text[i]) {
                    '"', '\'' -> { val end = lexer.stringEnd(i); key = unescape(text.substring(i + 1, end - 1)); i = end }
                    else -> {
                        var j = i
                        while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_' || text[j] == '$')) j++
                        if (j == i) { i = lexer.valueEnd(i); continue }
                        key = text.substring(i, j)
                        i = j
                    }
                }
                i = lexer.skipSpace(i)
                if (i >= text.length || text[i] != ':') { i = lexer.valueEnd(keyStart); continue }
                i = lexer.skipSpace(i + 1)
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                if (text[i] == '{') {
                    i = readObject(i, path)
                    continue
                }
                val end = lexer.valueEnd(i)
                var valueEnd = end
                while (valueEnd > i && text[valueEnd - 1].isWhitespace()) valueEnd--
                val source = text.substring(i, valueEnd)
                val q = source.firstOrNull()
                val single = q != null && q in "'\"`" && lexer.stringEnd(i) == valueEnd && !(q == '`' && "\${" in source)
                entries[path] = if (single) Entry(path, unescape(source.substring(1, source.length - 1)), Kind.TEXT, i, valueEnd, lineAt(text, i), q!!)
                else Entry(path, source, Kind.CODE, i, valueEnd, lineAt(text, i))
                i = end
            }
        }
    }

    /** Skips strings, template literals, comments and regular expressions in JavaScript (and JSON). */
    class Lexer(private val s: String) {
        fun skipSpace(from: Int): Int {
            var i = from
            while (i < s.length) {
                when {
                    s[i].isWhitespace() -> i++
                    s.startsWith("//", i) -> { val n = s.indexOf('\n', i); i = if (n < 0) s.length else n + 1 }
                    s.startsWith("/*", i) -> { val n = s.indexOf("*/", i + 2); i = if (n < 0) s.length else n + 2 }
                    else -> return i
                }
            }
            return i
        }

        /** The index after the string or template literal starting at [from]. */
        fun stringEnd(from: Int): Int {
            val q = s[from]
            var i = from + 1
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\\' -> i += 2
                    c == q -> return i + 1
                    q == '`' && c == '$' && i + 1 < s.length && s[i + 1] == '{' -> i = blockEnd(i + 1)
                    q != '`' && c == '\n' -> return i
                    else -> i++
                }
            }
            return s.length
        }

        /** The index after the brace block starting at [open]. */
        fun blockEnd(open: Int): Int {
            var depth = 0
            var i = open
            var prev = '('
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' || c == '\'' || c == '`' -> { i = stringEnd(i); prev = 'a'; continue }
                    s.startsWith("//", i) || s.startsWith("/*", i) -> { i = skipSpace(i); continue }
                    c == '/' && regexAllowed(prev) -> { i = regexEnd(i); prev = 'a'; continue }
                    c == '{' || c == '(' || c == '[' -> depth++
                    c == '}' || c == ')' || c == ']' -> { depth--; if (depth == 0) return i + 1 }
                }
                if (!c.isWhitespace()) prev = c
                i++
            }
            return s.length
        }

        /** The index of the comma or closing bracket ending the value that starts at [from]. */
        fun valueEnd(from: Int): Int {
            var depth = 0
            var i = from
            var prev = '='
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' || c == '\'' || c == '`' -> { i = stringEnd(i); prev = 'a'; continue }
                    s.startsWith("//", i) || s.startsWith("/*", i) -> { i = skipSpace(i); continue }
                    c == '/' && regexAllowed(prev) -> { i = regexEnd(i); prev = 'a'; continue }
                    c == '{' || c == '(' || c == '[' -> depth++
                    c == '}' || c == ')' || c == ']' -> { if (depth == 0) return i; depth-- }
                    c == ',' && depth == 0 -> return i
                }
                if (!c.isWhitespace()) prev = c
                i++
            }
            return s.length
        }

        private fun regexAllowed(prev: Char) = prev in "(,=:[!&|?{};+-*%<>~^" || prev == '\n'

        private fun regexEnd(from: Int): Int {
            var i = from + 1
            var inClass = false
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\\' -> i++
                    c == '[' -> inClass = true
                    c == ']' -> inClass = false
                    c == '/' && !inClass -> { i++; while (i < s.length && s[i].isLetter()) i++; return i }
                    c == '\n' -> return i
                }
                i++
            }
            return s.length
        }

        /**
         * For each `{` of the code (outside strings, comments and regular expressions): the `{` that
         * encloses it, or -1 at the top level.
         */
        fun braceParents(): Map<Int, Int> {
            val out = HashMap<Int, Int>()
            val stack = ArrayDeque<Int>()
            var i = 0
            var prev = ';'
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' || c == '\'' -> { i = stringEnd(i); prev = 'a'; continue }
                    c == '`' -> { i = stringEnd(i); prev = 'a'; continue }
                    s.startsWith("//", i) || s.startsWith("/*", i) -> { i = skipSpace(i); continue }
                    c == '/' && regexAllowed(prev) -> { i = regexEnd(i); prev = 'a'; continue }
                    c == '{' -> { out[i] = stack.lastOrNull() ?: -1; stack.addLast(i) }
                    c == '}' -> stack.removeLastOrNull()
                }
                if (!c.isWhitespace()) prev = c
                i++
            }
            return out
        }
    }
}
