package dev.dockside.release

import com.intellij.openapi.diagnostic.thisLogger
import dev.dockside.release.Finding.Severity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.ln

/**
 * gitleaks' rules for secrets (about 200 providers, kept up to date by its maintainers), run by
 * Dockside itself: gitleaks the program is not needed. The rules are copied from a gitleaks release
 * into `security/gitleaks-rules.json` by `plugin/scripts/gitleaks` (MIT, notice in
 * `security/gitleaks-LICENSE.txt`), and matched the way gitleaks matches them: keywords first, then
 * the regex, the secret's group, its entropy, and the allowlists.
 *
 * What goes into an app differs from what goes into a repository, so a few rules are left out or
 * judged differently (see [LEFT_OUT], [IDENTIFIERS], [PUBLIC]); [SecurityChecks]' own patterns,
 * which give advice for apps, win where both find the same thing.
 */
object GitleaksRules {
    class Allowlist(val all: Boolean, val target: String, val regexes: List<Regex>, val stopwords: List<String>, val paths: List<Regex>)

    class Rule(
        val id: String,
        val name: String,
        val description: String,
        val regex: Regex,
        val path: Regex?,
        val secretGroup: Int,
        val entropy: Double?,
        val keywords: List<String>,
        val allowlists: List<Allowlist>,
        val severity: Severity,
        val advice: String,
    )

    /** A secret found: [offset] and [end] are where the secret itself is in the text. */
    class Hit(val rule: Rule, val secret: String, val offset: Int, val end: Int)

    /**
     * Not used: the catch-all rule (SecurityChecks' "Hard-coded secret" is a stricter version, since
     * the catch-all flags every `key = "…"`), rules SecurityChecks replaces with advice for apps
     * (Google API keys ship in apps by design and need restricting; Stripe's test and live keys
     * differ; a JWT may be a Supabase service key), and a rule that matches file names only.
     */
    val LEFT_OUT = setOf("generic-api-key", "gcp-api-key", "stripe-access-token", "jwt", "jwt-base64", "pkcs12-file")

    /** Identifiers, not secrets: an app holds an OAuth client id or an account id by design. */
    val IDENTIFIERS = setOf(
        "adobe-client-id", "asana-client-id", "bitbucket-client-id", "discord-client-id", "linkedin-client-id",
        "looker-client-id", "messagebird-client-id", "plaid-client-id", "sendbird-access-id", "sumologic-access-id",
        "new-relic-user-api-id",
    )

    /** Keys made for apps and web pages: anyone can use them, so they are restricted rather than hidden. */
    val PUBLIC = mapOf(
        "mapbox-api-token" to "Mapbox public tokens ship in apps: restrict this one to your app's URLs or bundle ids in your Mapbox account.",
        "algolia-api-key" to "Only a search-only key may ship in an app: an admin or write key lets anyone change or delete the index.",
        "new-relic-browser-api-token" to "A browser key is meant to be public; check it is not an ingest or user key.",
        "contentful-delivery-api-token" to "A delivery token reads published content only; make sure it is not a management or preview token.",
        "flutterwave-public-key" to "The public key may ship in an app; the secret key (FLWSECK-) may not.",
        "lob-pub-api-key" to "Lob's publishable key may ship in an app; the secret key may not.",
        "mailgun-pub-key" to "Mailgun's public validation key may ship in an app; the private API key may not.",
        "gitlab-feature-flag-client-token" to "A feature-flag client token reads flags only and is meant for clients.",
        "easypost-test-api-token" to "A test key: fine in a test build, never in a release.",
    )

    private const val SERVER_SIDE = "Anyone can read it from the app: keep it on a server and revoke this one."

    class RuleSet(val version: String, val rules: List<Rule>, val skipped: List<String>, private val globalRegexes: List<Regex>, private val globalStopwords: List<String>) {
        /** The secrets [text] holds, by gitleaks' rules. [path] (relative, with /) lets path-specific rules apply. */
        fun find(text: CharSequence, path: String? = null): List<Hit> {
            val lower = text.toString().lowercase()
            val out = mutableListOf<Hit>()
            for (rule in rules) {
                if (rule.path != null && (path == null || !rule.path.containsMatchIn(path))) continue
                if (rule.keywords.isNotEmpty() && rule.keywords.none { lower.contains(it) }) continue
                for (m in rule.regex.findAll(text)) {
                    // The secret is the rule's group, else the first group, else the whole match (as gitleaks does).
                    val group = when {
                        rule.secretGroup > 0 -> if (rule.secretGroup < m.groups.size) m.groups[rule.secretGroup] else null
                        m.groups.size > 1 -> m.groups[1]
                        else -> null
                    }
                    val secret = group?.value ?: m.value
                    val start = group?.range?.first ?: m.range.first
                    if (secret.isBlank()) continue
                    if (rule.entropy != null && entropy(secret) < rule.entropy) continue
                    if (globalRegexes.any { it.containsMatchIn(secret) }) continue
                    val lowerSecret = secret.lowercase()
                    if (globalStopwords.any { lowerSecret.contains(it) }) continue
                    if (rule.allowlists.any { allowed(it, secret, m.value, lineAround(text, m.range), path) }) continue
                    out += Hit(rule, secret, start, start + secret.length)
                }
            }
            return out.sortedBy { it.offset }
        }

        private fun allowed(a: Allowlist, secret: String, match: String, line: CharSequence, path: String?): Boolean {
            val target: CharSequence = when (a.target) {
                "match" -> match
                "line" -> line
                else -> secret
            }
            val checks = mutableListOf<Boolean>()
            if (a.regexes.isNotEmpty()) checks += a.regexes.any { it.containsMatchIn(target) }
            if (a.stopwords.isNotEmpty()) checks += secret.lowercase().let { s -> a.stopwords.any { s.contains(it) } }
            if (a.paths.isNotEmpty()) checks += path != null && a.paths.any { it.containsMatchIn(path) }
            if (checks.isEmpty()) return false
            return if (a.all) checks.all { it } else checks.any { it }
        }
    }

    /** The rules shipped with the plugin, compiled once. */
    val shipped: RuleSet by lazy {
        val text = GitleaksRules::class.java.getResourceAsStream("/security/gitleaks-rules.json")?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: return@lazy RuleSet("none", emptyList(), emptyList(), emptyList(), emptyList())
        load(text)
    }

    fun load(json: String): RuleSet {
        val root = Json.parseToJsonElement(json).jsonObject
        val rules = mutableListOf<Rule>()
        val skipped = mutableListOf<String>()
        for (element in root["rules"] as? JsonArray ?: JsonArray(emptyList())) {
            val r = element as? JsonObject ?: continue
            val id = r.string("id") ?: continue
            val source = r.string("regex")
            if (id in LEFT_OUT || id in IDENTIFIERS || source == null) continue
            val allowlists = (r["allowlists"] as? JsonArray).orEmpty().mapNotNull { a ->
                val o = a as? JsonObject ?: return@mapNotNull null
                Allowlist(
                    all = o.string("condition").equals("AND", ignoreCase = true),
                    target = o.string("regexTarget") ?: "secret",
                    regexes = o.strings("regexes").mapNotNull(::compile),
                    stopwords = o.strings("stopwords").map { it.lowercase() },
                    paths = o.strings("paths").mapNotNull(::compile),
                )
            }
            val regex = compile(if (allowlists.any { it.target == "match" }) source else withoutLeadingContext(source))
            if (regex == null) {
                skipped += id
                continue
            }
            val public = PUBLIC[id]
            rules += Rule(
                id = id,
                name = name(id),
                description = r.string("description").orEmpty(),
                regex = regex,
                path = r.string("path")?.let(::compile),
                secretGroup = (r["secretGroup"] as? JsonPrimitive)?.intOrNull ?: 0,
                entropy = (r["entropy"] as? JsonPrimitive)?.doubleOrNull,
                keywords = r.strings("keywords").map { it.lowercase() },
                allowlists = allowlists,
                severity = if (public != null) Severity.WARNING else Severity.ERROR,
                advice = public ?: SERVER_SIDE,
            )
        }
        if (skipped.isNotEmpty()) thisLogger().warn("gitleaks rules that do not compile on the JVM: $skipped")
        val global = root["allowlist"] as? JsonObject
        return RuleSet(
            version = root.string("version") ?: "unknown",
            rules = rules,
            skipped = skipped,
            globalRegexes = global?.strings("regexes").orEmpty().mapNotNull(::compile),
            globalStopwords = global?.strings("stopwords").orEmpty().map { it.lowercase() },
        )
    }

    /**
     * Many rules start with up to 50 optional characters before their keyword (`[\w.-]{0,50}?api…`).
     * They change where a match starts, never whether it matches or which part is the secret, but
     * Java's engine tries them at every position: on a production bundle, 8 such rules took most of
     * the time. Left out, except where an allowlist looks at the whole match.
     */
    fun withoutLeadingContext(re2: String): String = LEADING_CONTEXT.replace(re2) { it.groupValues[1] }

    private val LEADING_CONTEXT = Regex("""^(\(\?i\))?\[\\w\.-\]\{0,50\}\?""")

    /** Go's RE2 syntax as Java's: named groups and POSIX classes are written differently. */
    fun javaRegex(re2: String): String = re2
        .replace("(?P<", "(?<")
        .replace("[:alnum:]", "\\p{Alnum}").replace("[:alpha:]", "\\p{Alpha}").replace("[:digit:]", "\\p{Digit}")
        .replace("[:upper:]", "\\p{Upper}").replace("[:lower:]", "\\p{Lower}").replace("[:xdigit:]", "\\p{XDigit}")
        .replace("[:space:]", "\\s").replace("[:punct:]", "\\p{Punct}").replace("[:word:]", "\\w")

    private fun compile(re2: String): Regex? = runCatching { Regex(javaRegex(re2)) }.getOrNull()

    /** Shannon entropy in bits per character, as gitleaks measures it. */
    fun entropy(s: String): Double {
        if (s.isEmpty()) return 0.0
        val counts = s.groupingBy { it }.eachCount()
        return counts.values.sumOf { c -> val p = c.toDouble() / s.length; -p * ln(p) / ln(2.0) }
    }

    /** "github-fine-grained-pat" as "GitHub fine-grained PAT". */
    fun name(id: String): String {
        val parts = id.split('-')
        val words = parts.map { w -> WORDS[w] ?: w }
        // A brand keeps its own case ("npm access token"); other names start with a capital.
        val text = words.joinToString(" ")
        return if (parts.first() in WORDS) text else text.replaceFirstChar { it.uppercaseChar() }
    }

    private val WORDS = mapOf(
        "api" to "API", "aws" to "AWS", "pat" to "PAT", "oauth" to "OAuth", "id" to "ID", "url" to "URL", "ci" to "CI",
        "cicd" to "CI/CD", "github" to "GitHub", "gitlab" to "GitLab", "npm" to "npm", "pypi" to "PyPI", "openai" to "OpenAI",
        "jwt" to "JWT", "yaml" to "YAML", "ssh" to "SSH", "sdk" to "SDK", "ad" to "AD", "ca" to "CA", "1password" to "1Password",
        "digitalocean" to "DigitalOcean", "hubspot" to "HubSpot", "launchdarkly" to "LaunchDarkly", "sendgrid" to "SendGrid",
        "planetscale" to "PlanetScale", "huggingface" to "Hugging Face", "rubygems" to "RubyGems", "nuget" to "NuGet",
        "mailchimp" to "Mailchimp", "openshift" to "OpenShift", "droneci" to "Drone CI", "travisci" to "Travis CI", "tf" to "Terraform",
        "ptt" to "pipeline trigger token", "rrt" to "runner registration token", "scim" to "SCIM", "pub" to "public",
    )

    private fun lineAround(text: CharSequence, range: IntRange): CharSequence {
        var start = range.first
        while (start > 0 && text[start - 1] != '\n') start--
        var end = range.last + 1
        while (end < text.length && text[end] != '\n') end++
        return text.subSequence(start, end)
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.strings(key: String) = (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}
