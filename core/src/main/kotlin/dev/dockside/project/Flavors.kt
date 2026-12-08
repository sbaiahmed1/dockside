package dev.dockside.project

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** One build flavour of the app (int, qua, prd…): the environment variables that select it. */
data class Flavor(val name: String, val env: Map<String, String>)

/**
 * The flavours of an app and how they were found. [variable] is the environment variable the app
 * config reads (`APP_ENV`), [default] the flavour the config falls back to without it.
 */
data class Flavors(val variable: String?, val flavors: List<Flavor>, val default: String?, val sources: List<String>) {
    fun named(name: String?): Flavor? = flavors.firstOrNull { it.name == name }
}

/**
 * Finds an Expo / React Native app's flavours where projects declare them:
 * - package.json scripts that set a variable before a command (`APP_ENV=int expo run:ios`, `cross-env`);
 * - app.config.ts / .js reading `process.env.X` and comparing it (switch/case, ===, a union type, `?? 'prd'`);
 * - `.env.<name>` files (in the app root and fastlane/) that set that variable;
 * - eas.json build profiles whose `env` sets it (or, with no variable found, profiles with an env of their own).
 * A variable is a flavour switch when it takes two values or more.
 */
object FlavorDetector {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val configNames = listOf("app.config.ts", "app.config.js", "app.config.mjs", "app.config.cjs", "app.config.mts", "app.config.cts")
    private val notFlavourEnvFiles = setOf("local", "example", "sample", "template", "defaults", "dist", "test", "development", "production")

    fun detect(root: File): Flavors? {
        val scripts = File(root, "package.json").takeIf { it.isFile }?.let { scriptValues(it.readText()) }.orEmpty()
        val configFile = configNames.map { File(root, it) }.firstOrNull { it.isFile }
        val config = configFile?.let { configValues(it.readText()) }.orEmpty()
        val envFiles = envFiles(root)
        val eas = File(root, "eas.json").takeIf { it.isFile }?.let { easProfiles(it.readText()) }.orEmpty()

        // The variable with the most evidence; the config's own reading counts most.
        val candidates = (scripts.keys + config.keys).filter { v ->
            (scripts[v].orEmpty() + config[v]?.values.orEmpty()).toSet().size >= 2
        }
        val variable = candidates.maxByOrNull { v ->
            (if (v in config) 4 else 0) + (if (v in scripts) 3 else 0) +
                envFiles.count { v in it.second } + eas.count { v in it.second } +
                (if (Regex("ENV|FLAVOU?R|VARIANT|STAGE", RegexOption.IGNORE_CASE).containsMatchIn(v)) 1 else 0)
        }
        if (variable == null) {
            // No switch variable: eas.json profiles that each bring their own environment.
            val profiles = eas.filter { it.second.isNotEmpty() }
            if (profiles.size < 2) return null
            return Flavors(null, profiles.map { Flavor(it.first, it.second) }, null, listOf("eas.json"))
        }
        val sources = mutableListOf<String>()
        val values = LinkedHashSet<String>()
        config[variable]?.let { values += it.values; sources += configFile!!.name }
        scripts[variable]?.let { values += it; sources += "package.json" }
        envFiles.mapNotNull { (file, env) -> env[variable]?.let { file to it } }.takeIf { it.isNotEmpty() }?.let { found ->
            values += found.map { it.second }
            sources += found.map { it.first }
        }
        eas.mapNotNull { it.second[variable] }.takeIf { it.isNotEmpty() }?.let { values += it; sources += "eas.json" }
        val default = config[variable]?.default
        return Flavors(variable, values.filter { it.isNotBlank() }.map { Flavor(it, mapOf(variable to it)) }, default, sources.distinct())
    }

    /** Variables set before an expo / react-native / eas command in package.json scripts, with their values in order. */
    fun scriptValues(packageJson: String): Map<String, List<String>> {
        val scripts = runCatching { json.parseToJsonElement(packageJson).jsonObject["scripts"]?.jsonObject }.getOrNull() ?: return emptyMap()
        val found = LinkedHashMap<String, LinkedHashSet<String>>()
        val command = Regex("""((?:\b[A-Z][A-Z0-9_]*=(?:"[^"]*"|'[^']*'|[^\s&;|]+)\s+)+)(?:(?:npx|yarn|pnpm|bunx|bun)\s+)?(?:expo|react-native|eas)\b""")
        val assignment = Regex("""\b([A-Z][A-Z0-9_]*)=("[^"]*"|'[^']*'|[^\s&;|]+)""")
        for (script in scripts.values) {
            val text = runCatching { script.jsonPrimitive.contentOrNull }.getOrNull() ?: continue
            for (match in command.findAll(text.replace("cross-env ", ""))) {
                for (a in assignment.findAll(match.groupValues[1])) {
                    found.getOrPut(a.groupValues[1]) { LinkedHashSet() } += a.groupValues[2].trim('"', '\'')
                }
            }
        }
        return found.mapValues { it.value.toList() }
    }

    data class ConfigVariable(val values: List<String>, val default: String?)

    /** Variables the app config reads from process.env, with the values it compares them to and its fallback. */
    fun configValues(text: String): Map<String, ConfigVariable> {
        val code = stripComments(text)
        val result = LinkedHashMap<String, ConfigVariable>()
        val reads = Regex("""process\.env(?:\.([A-Z_][A-Z0-9_]*)|\[\s*['"]([A-Z_][A-Z0-9_]*)['"]\s*])""")
        for (variable in reads.findAll(code).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.distinct()) {
            val read = """process\.env(?:\.$variable\b|\[\s*['"]$variable['"]\s*])"""
            val values = LinkedHashSet<String>()
            var default: String? = null
            // `const appEnv = (process.env.APP_ENV as AppEnv) ?? 'prd'`: the names it goes by, its type, its fallback.
            val names = mutableListOf(read)
            Regex("""(?:const|let|var)\s+(\w+)\s*(?::\s*(\w+))?\s*=\s*([^;\n]*$read[^;\n]*)""").findAll(code).forEach { m ->
                names += """\b${m.groupValues[1]}\b"""
                val statement = m.groupValues[3]
                default = default ?: Regex("""(?:\?\?|\|\|)\s*['"]([^'"]+)['"]""").find(statement)?.groupValues?.get(1)
                val type = m.groupValues[2].ifEmpty { Regex("""\bas\s+(\w+)""").find(statement)?.groupValues?.get(1).orEmpty() }
                if (type.isNotEmpty()) values += unionType(code, type)
            }
            for (name in names) {
                // switch (appEnv) { case 'int': … }
                Regex("""switch\s*\(\s*(?:\(\s*)?$name[^)]*\)\s*\{""").findAll(code).forEach { m ->
                    val body = code.substring(m.range.last, blockEnd(code, m.range.last))
                    Regex("""case\s+['"]([^'"]+)['"]""").findAll(body).forEach { values += it.groupValues[1] }
                }
                // appEnv === 'int', 'int' === appEnv
                Regex("""$name\s*[!=]==?\s*['"]([^'"]+)['"]""").findAll(code).forEach { values += it.groupValues[1] }
                Regex("""['"]([^'"]+)['"]\s*[!=]==?\s*$name""").findAll(code).forEach { values += it.groupValues[1] }
            }
            default?.let { if (values.isNotEmpty()) values += it }
            if (values.isNotEmpty()) result[variable] = ConfigVariable(values.toList(), default)
        }
        return result
    }

    /** `type AppEnv = 'int' | 'qua' | 'prd'`'s values. */
    private fun unionType(code: String, name: String): List<String> {
        val declaration = Regex("""type\s+$name\s*=\s*([^;]+?)(?:;|\n\s*\n|\n(?=\s*(?:export|const|let|type|interface|function)\b))""").find(code) ?: return emptyList()
        return Regex("""['"]([^'"]+)['"]""").findAll(declaration.groupValues[1]).map { it.groupValues[1] }.toList()
    }

    /** The index after the brace that closes the one before [openIndex]. */
    private fun blockEnd(code: String, openIndex: Int): Int {
        var depth = 1
        var i = openIndex + 1
        while (i < code.length && depth > 0) {
            when (code[i]) { '{' -> depth++; '}' -> depth-- }
            i++
        }
        return i
    }

    private fun stripComments(code: String): String =
        code.replace(Regex("""/\*[\s\S]*?\*/"""), " ").replace(Regex("""(?m)(^|[^:'"\\])//.*$"""), "$1")

    /** `.env.<name>` files in the app root and fastlane/ (not .local, .example…), with their variables. */
    fun envFiles(root: File): List<Pair<String, Map<String, String>>> =
        listOf(root, File(root, "fastlane")).flatMap { dir ->
            dir.listFiles { f -> f.isFile && f.name.startsWith(".env.") }.orEmpty().sortedBy { it.name }.mapNotNull { file ->
                val parts = file.name.removePrefix(".env.").split('.')
                if (parts.any { it in notFlavourEnvFiles }) return@mapNotNull null
                (if (dir == root) file.name else "fastlane/${file.name}") to parseEnv(file.readText())
            }
        }

    fun parseEnv(text: String): Map<String, String> = text.lineSequence().mapNotNull { line ->
        val m = Regex("""^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$""").find(line) ?: return@mapNotNull null
        if (line.trimStart().startsWith("#")) return@mapNotNull null
        m.groupValues[1] to m.groupValues[2].substringBefore(" #").trim().trim('"', '\'')
    }.toMap()

    /** eas.json build profiles with their `env`. */
    fun easProfiles(text: String): List<Pair<String, Map<String, String>>> {
        val build = runCatching { json.parseToJsonElement(text).jsonObject["build"]?.jsonObject }.getOrNull() ?: return emptyList()
        return build.mapNotNull { (name, profile) ->
            val env = (profile as? JsonObject)?.get("env") as? JsonObject
            name to env?.mapValues { runCatching { it.value.jsonPrimitive.content }.getOrDefault("") }.orEmpty()
        }
    }
}
