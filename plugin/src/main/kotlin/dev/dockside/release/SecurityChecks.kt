package dev.dockside.release

import dev.dockside.network.NetworkRequest
import dev.dockside.release.Finding.Platform
import dev.dockside.release.Finding.Severity
import dev.dockside.storage.StorageService
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.URI
import java.util.Base64

/**
 * Security checks before a release: secrets that end up in the app (the production JavaScript
 * bundle, the app's code, public .env values), tokens kept in plain storage (Async Storage, MMKV),
 * and plain-HTTP traffic (what the app sent, and what its configuration allows). Values found are
 * shown shortened, never in full.
 */
object SecurityChecks {
    data class SecretPattern(val name: String, val regex: Regex, val severity: Severity, val advice: String)

    private const val SERVER_SIDE = "Anyone can read it from the app: keep it on a server and revoke this one."

    val SECRETS = listOf(
        SecretPattern("AWS access key", Regex("""\b(AKIA|ASIA)[0-9A-Z]{16}\b"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("Private key", Regex("""-----BEGIN (RSA |EC |DSA |OPENSSH |PGP |ENCRYPTED )?PRIVATE KEY-----"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("Stripe secret key", Regex("""\b[sr]k_live_[0-9a-zA-Z]{16,}"""), Severity.ERROR, "Apps may only hold the publishable key (pk_live_…). $SERVER_SIDE"),
        SecretPattern("Stripe test secret key", Regex("""\b[sr]k_test_[0-9a-zA-Z]{16,}"""), Severity.WARNING, "Apps may only hold the publishable key (pk_…)."),
        SecretPattern("GitHub token", Regex("""\b(gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{60,})\b"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("Slack token", Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("Anthropic API key", Regex("""\bsk-ant-[A-Za-z0-9_-]{32,}"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("OpenAI API key", Regex("""\bsk-(proj-|svcacct-)?[A-Za-z0-9_-]{40,}"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("SendGrid API key", Regex("""\bSG\.[A-Za-z0-9_-]{22}\.[A-Za-z0-9_-]{43}\b"""), Severity.ERROR, SERVER_SIDE),
        SecretPattern("Twilio API key", Regex("""\bSK[0-9a-f]{32}\b"""), Severity.WARNING, SERVER_SIDE),
        SecretPattern("Mailgun API key", Regex("""\bkey-[0-9a-zA-Z]{32}\b"""), Severity.WARNING, SERVER_SIDE),
        SecretPattern("Google API key", Regex("""\bAIza[0-9A-Za-z_-]{35}\b"""), Severity.WARNING,
            "Google API keys ship in apps by design (Firebase, Maps), so anyone can use this one: restrict it to the app's bundle id / package and signing certificate, and to the APIs it needs, in Google Cloud's console."),
        SecretPattern("JSON Web Token", Regex("""\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"""), Severity.WARNING,
            "A token written into the app: anyone can use it until it expires. Tokens should come from signing in."),
        SecretPattern("Hard-coded secret", Regex("""(?i)["']?\b(client_?secret|api_?secret|secret_?key|private_?key|password|passwd|access_?token|auth_?token)\b["']?\s*[:=]\s*["']([^"'\s]{12,})["']"""), Severity.WARNING, SERVER_SIDE),
    )

    data class SecretHit(val pattern: SecretPattern, val value: String, val offset: Int)

    /**
     * The secrets in [text], each value once, most specific first: Dockside's own patterns (with
     * advice for apps), then gitleaks' rules for every other provider ([GitleaksRules]), then the
     * catch-all "Hard-coded secret" for what no rule names. Text one of them found is not reported
     * again by the next. [path] is the file's path relative to the app, for rules about certain files.
     */
    fun findSecrets(text: String, path: String? = null, rules: GitleaksRules.RuleSet = GitleaksRules.shipped): List<SecretHit> {
        val out = mutableListOf<SecretHit>()
        val seen = HashSet<String>()
        val spans = mutableListOf<IntRange>()
        fun taken(range: IntRange) = spans.any { it.first <= range.last && range.first <= it.last }
        for (p in SECRETS.filter { it.name != HARD_CODED }) {
            for (m in p.regex.findAll(text)) {
                spans += m.range
                if (!seen.add(m.value)) continue
                // A JWT may be a Supabase service key: full access to the database.
                val pattern = if (p.name == "JSON Web Token" && jwtRole(m.value) == "service_role") {
                    SecretPattern("Supabase service role key", p.regex, Severity.ERROR, "It bypasses row-level security: only the anon key may ship in an app. $SERVER_SIDE")
                } else p
                out += SecretHit(pattern, m.value, m.range.first)
            }
        }
        for (hit in rules.find(text, path)) {
            val range = hit.offset until hit.end
            if (taken(range)) continue
            spans += range
            if (!seen.add(hit.secret)) continue
            out += SecretHit(SecretPattern(hit.rule.name, hit.rule.regex, hit.rule.severity, "${hit.rule.advice} (gitleaks rule ${hit.rule.id})"), hit.secret, hit.offset)
        }
        val generic = SECRETS.first { it.name == HARD_CODED }
        for (m in generic.regex.findAll(text)) {
            val value = m.groups[2] ?: continue
            if (placeholder(value.value) || taken(value.range) || !seen.add(value.value)) continue
            out += SecretHit(generic, value.value, m.range.first)
        }
        return out.sortedBy { it.offset }
    }

    private const val HARD_CODED = "Hard-coded secret"

    /** Not a secret: a placeholder, a reference, or a plain word ("new-password", an autofill hint). */
    private fun placeholder(v: String) = Regex("""^[A-Za-z]+([_-][A-Za-z]+)*$""").matches(v) || Regex("""(?i)^(x+|\*+|\.+|<.*>|\$\{.*}|%.*%|your[_-]?\w*|change[_-]?me|placeholder|example\w*|test|password\d*|secret)$""").matches(v) ||
        v.startsWith("process.env") || v.contains(' ')

    /** The "role" claim of a JWT. */
    fun jwtRole(token: String): String? = runCatching {
        val payload = String(Base64.getUrlDecoder().decode(token.split('.')[1].padEnd((token.split('.')[1].length + 3) / 4 * 4, '=')))
        (dev.dockside.cdp.CdpClient.json.parseToJsonElement(payload).jsonObject["role"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()

    /** "sk_live_ab…9x": enough to recognize, not to use. */
    fun redact(value: String): String = if (value.length <= 10) value.take(2) + "…" else value.take(6) + "…" + value.takeLast(2)

    private val SKIPPED = setOf("node_modules", "ios", "android", ".expo", ".git", "build", "dist", ".dockside", "coverage", "__tests__")

    /* Without the app: the project's files ----------------------------------------------------- */

    fun projectChecks(root: File): List<Finding> {
        val app = AppFiles(root)
        val out = mutableListOf<Finding>()
        out += envFiles(app)
        out += sourceSecrets(root)
        out += httpInSource(root)
        if (app.hasIos) out += transportSecurity(app)
        if (app.hasAndroid) out += cleartext(app) + backups(app)
        return out
    }

    /** .env values: EXPO_PUBLIC_ ones (and every one with react-native-config) are written into the app. */
    fun envFiles(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val deps = (app.packageJson?.get("dependencies") as? JsonObject)?.keys.orEmpty()
        val allPublic = "react-native-config" in deps
        val files = app.root.listFiles { f -> f.isFile && (f.name == ".env" || f.name.startsWith(".env.")) && !f.name.endsWith(".example") && !f.name.endsWith(".sample") }.orEmpty()
        var publicCount = 0
        for (file in files.sortedBy { it.name }) {
            file.readLines().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || '=' !in line) return@forEachIndexed
                val key = line.substringBefore('=').removePrefix("export ").trim()
                val value = line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
                val public = allPublic || key.startsWith("EXPO_PUBLIC_")
                if (!public) return@forEachIndexed
                publicCount++
                val secret = findSecrets(value).firstOrNull { it.pattern.severity == Severity.ERROR }
                val named = Regex("""(?i)(SECRET|PRIVATE|PASSWORD|PASSWD|SERVICE_ROLE|ADMIN_KEY|MASTER_KEY)""").containsMatchIn(key)
                if (secret != null || named) {
                    out += Finding(Severity.ERROR, "Secrets", Platform.BOTH, "$key in ${file.name} ships in the app",
                        (if (allPublic) "react-native-config writes every .env value into the native app" else "EXPO_PUBLIC_ variables are written into the JavaScript bundle") +
                            ", where anyone can read them" + (secret?.let { " (a ${it.pattern.name}: ${redact(it.value)})" } ?: "") + ". Keep secrets on a server.", file, i + 1)
                }
            }
        }
        if (files.isNotEmpty() && out.isEmpty()) {
            out += Finding(Severity.OK, "Secrets", Platform.BOTH, "No secret among the public .env values", "$publicCount value(s) ship in the app; none looks like a secret.")
        }
        return out
    }

    /** Secrets written in the app's own JavaScript and TypeScript. */
    fun sourceSecrets(root: File): List<Finding> {
        val out = mutableListOf<Finding>()
        root.walkTopDown().onEnter { it == root || (it.name !in SKIPPED && !it.name.startsWith(".")) }
            .filter { it.isFile && it.extension in setOf("js", "jsx", "ts", "tsx", "json") && it.length() < 1_000_000 && it.name !in setOf("package.json", "package-lock.json", "tsconfig.json", "app.json", "eas.json") }
            .forEach { file ->
                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                for (hit in findSecrets(text, file.relativeTo(root).invariantSeparatorsPath)) {
                    val line = text.substring(0, hit.offset).count { it == '\n' } + 1
                    out += Finding(hit.pattern.severity, "Secrets", Platform.BOTH, "${hit.pattern.name} in ${file.name}", "${redact(hit.value)}: ${hit.pattern.advice}", file, line)
                }
            }
        return out
    }

    private val LOCAL_HOST = Regex("""^(localhost|127\.\d+\.\d+\.\d+|0\.0\.0\.0|10\.0\.2\.2|10\.0\.3\.2|\[::1]|[\w-]+\.local|[\w.-]+\.test|[\w.-]+\.invalid)$""")
    private val PRIVATE_HOST = Regex("""^(10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+)$""")
    private val NOT_REQUESTS = Regex("""^(www\.w3\.org|schemas\.android\.com|schemas\.microsoft\.com|ns\.adobe\.com|purl\.org|xmlns\.com|json-schema\.org|www\.apple\.com/DTDs)""")

    /** http:// addresses in the app's code (requests the app would make without TLS). */
    fun httpInSource(root: File): List<Finding> {
        val out = mutableListOf<Finding>()
        root.walkTopDown().onEnter { it == root || (it.name !in SKIPPED && !it.name.startsWith(".")) }
            .filter { it.isFile && it.extension in setOf("js", "jsx", "ts", "tsx") && it.length() < 1_000_000 }
            .forEach { file ->
                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                Regex("""["'`](http|ws)://([^/"'`\s:?#]+)""").findAll(text).forEach { m ->
                    val host = m.groupValues[2]
                    if (LOCAL_HOST.matches(host) || NOT_REQUESTS.containsMatchIn(host) || host.contains("\${")) return@forEach
                    val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                    out += if (PRIVATE_HOST.matches(host)) Finding(Severity.INFO, "Plain HTTP", Platform.BOTH, "${m.groupValues[1]}://$host in ${file.name}", "A local network address: fine for development, unreachable for users.", file, line)
                    else Finding(Severity.WARNING, "Plain HTTP", Platform.BOTH, "${m.groupValues[1]}://$host in ${file.name}",
                        "Requests without TLS can be read and changed on the way. iOS blocks them unless App Transport Security allows them, Android unless cleartext is allowed: use ${if (m.groupValues[1] == "ws") "wss" else "https"}://.", file, line)
                }
            }
        return out
    }

    /** iOS App Transport Security: what plain HTTP it allows. */
    fun transportSecurity(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val plist = app.infoPlistFile
        @Suppress("UNCHECKED_CAST")
        val ats = app.infoPlist["NSAppTransportSecurity"] as? Map<String, Any?>
        if (ats?.get("NSAllowsArbitraryLoads") == true) {
            out += Finding(Severity.WARNING, "Plain HTTP", Platform.IOS, "App Transport Security is off (NSAllowsArbitraryLoads)",
                "The app may load anything over plain HTTP, and App Review asks why. Allow only the domains that need it (NSExceptionDomains).", plist, Finding.lineOf(plist, "NSAllowsArbitraryLoads"))
        }
        if (ats?.get("NSAllowsArbitraryLoadsInWebContent") == true) {
            out += Finding(Severity.INFO, "Plain HTTP", Platform.IOS, "Web views may load plain HTTP (NSAllowsArbitraryLoadsInWebContent)", "", plist, Finding.lineOf(plist, "NSAllowsArbitraryLoadsInWebContent"))
        }
        @Suppress("UNCHECKED_CAST")
        (ats?.get("NSExceptionDomains") as? Map<String, Any?>)?.forEach { (domain, value) ->
            val settings = value as? Map<String, Any?> ?: return@forEach
            if (settings["NSExceptionAllowsInsecureHTTPLoads"] == true && !LOCAL_HOST.matches(domain)) {
                out += Finding(Severity.WARNING, "Plain HTTP", Platform.IOS, "Plain HTTP allowed for $domain", "NSExceptionAllowsInsecureHTTPLoads: requests to $domain are not encrypted.", plist, Finding.lineOf(plist, "<key>$domain</key>"))
            }
        }
        if (out.none { it.severity == Severity.WARNING }) {
            out += Finding(Severity.OK, "Plain HTTP", Platform.IOS, "App Transport Security requires HTTPS" + if (ats?.get("NSAllowsLocalNetworking") == true) " (local network allowed, for development)" else "")
        }
        return out
    }

    /** Android cleartext (plain HTTP) settings of release builds. */
    fun cleartext(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val manifest = app.manifestFile
        val target = app.androidSdk("target")?.first ?: 36
        val attr = app.applicationAttribute(app.manifest, "usesCleartextTraffic")
        if (attr == "true") {
            out += Finding(Severity.WARNING, "Plain HTTP", Platform.ANDROID, "Release builds allow plain HTTP (usesCleartextTraffic)",
                "Set it in src/debug/AndroidManifest.xml only (for Metro), or allow just the domains that need it with a network security config.", manifest, app.lineInManifest("usesCleartextTraffic"))
        } else if (attr == null && target < 28) {
            out += Finding(Severity.WARNING, "Plain HTTP", Platform.ANDROID, "Plain HTTP allowed (target API $target)", "Before API 28, cleartext is allowed unless the manifest says otherwise.", manifest, app.lineInManifest("<application"))
        }
        app.applicationAttribute(app.manifest, "networkSecurityConfig")?.removePrefix("@xml/")?.let { name ->
            val file = File(app.androidDir, "app/src/main/res/xml/$name.xml")
            val text = file.takeIf { it.isFile }?.readText().orEmpty()
            if (Regex("""<base-config[^>]*cleartextTrafficPermitted\s*=\s*"true"""").containsMatchIn(text)) {
                out += Finding(Severity.WARNING, "Plain HTTP", Platform.ANDROID, "Network security config allows plain HTTP everywhere", "base-config has cleartextTrafficPermitted=\"true\".", file, Finding.lineOf(file, "base-config"))
            }
            Regex("""<domain-config[^>]*cleartextTrafficPermitted\s*=\s*"true"[^>]*>(.*?)</domain-config>""", RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { m ->
                Regex("""<domain[^>]*>([^<]+)</domain>""").findAll(m.groupValues[1]).map { it.groupValues[1].trim() }.filter { !LOCAL_HOST.matches(it) }.forEach { d ->
                    out += Finding(Severity.WARNING, "Plain HTTP", Platform.ANDROID, "Plain HTTP allowed for $d", "Requests to $d are not encrypted.", file, Finding.lineOf(file, d))
                }
            }
        }
        if (out.isEmpty()) {
            out += Finding(Severity.OK, "Plain HTTP", Platform.ANDROID, "Release builds require HTTPS" + if (app.debugManifest.contains("usesCleartextTraffic=\"true\"")) " (plain HTTP in development builds only)" else "")
        }
        return out
    }

    /** Android backups copy the app's files, Async Storage included, unless rules leave them out. */
    fun backups(app: AppFiles): List<Finding> {
        val allow = app.applicationAttribute(app.manifest, "allowBackup")
        if (allow == "false") return listOf(Finding(Severity.OK, "Storage", Platform.ANDROID, "Backups are off (allowBackup=\"false\")"))
        val rules = listOfNotNull(app.applicationAttribute(app.manifest, "dataExtractionRules"), app.applicationAttribute(app.manifest, "fullBackupContent"))
        return listOf(Finding(Severity.INFO, "Storage", Platform.ANDROID, "Backups include the app's data" + (if (rules.isNotEmpty()) " (with rules: ${rules.joinToString { it.removePrefix("@xml/") }})" else ""),
            "Google's backups copy the app's files and databases, Async Storage and MMKV included, to the user's other devices. Keep tokens in SecureStore / Keystore, or exclude them" +
                (if (rules.isEmpty()) " with dataExtractionRules" else " in those rules") + ".", app.manifestFile, app.lineInManifest("allowBackup")))
    }

    /* The production bundle ------------------------------------------------------------------- */

    /** Secrets in the production JavaScript bundle, attributed to their source files through its map. */
    fun bundleSecrets(bundle: String, map: String?, root: File?): List<Finding> {
        val hits = findSecrets(bundle)
        val lineStarts = IntArray(bundle.count { it == '\n' } + 1).also { starts ->
            var n = 1
            bundle.forEachIndexed { i, c -> if (c == '\n') starts[n++] = i + 1 }
        }
        val positions = hits.map { h ->
            var line = java.util.Arrays.binarySearch(lineStarts, h.offset)
            if (line < 0) line = -line - 2
            line to h.offset - lineStarts[line]
        }
        val sources = map?.let { runCatching { dev.dockside.bundle.BundleAnalyzer.locate(it, positions) }.getOrNull() }
        val out = hits.mapIndexed { i, hit ->
            val source = sources?.getOrNull(i)
            val path = source?.first
            val pkg = path?.let(dev.dockside.bundle.BundleAnalyzer::packageOf)
            val file = path?.let { File(it) }?.let { if (it.isAbsolute) it else root?.let { r -> File(r, path) } }?.takeIf { it.isFile }
            val inLibrary = pkg != null && pkg != "(app)" && pkg != "(metro runtime)"
            val severity = if (inLibrary && hit.pattern.severity == Severity.ERROR) Severity.WARNING else hit.pattern.severity
            Finding(severity, "Secrets", Platform.BOTH, "${hit.pattern.name} in the JavaScript bundle" + (if (inLibrary) " ($pkg)" else ""),
                "${redact(hit.value)}" + (path?.let { " from ${it.substringAfterLast("node_modules/").let { p -> if (inLibrary) p else File(p).name }}:${source?.second}" } ?: "") +
                    ": ${hit.pattern.advice}" + (if (inLibrary) " It comes from a library: check whether it is a real key." else ""), file, if (file != null) source?.second ?: 0 else 0)
        }
        return out.ifEmpty { listOf(Finding(Severity.OK, "Secrets", Platform.BOTH, "No secret found in the production bundle", "${bundle.length / 1024} KB of JavaScript checked.")) }
    }

    /* The running app ------------------------------------------------------------------------- */

    private val TOKEN_KEY = Regex("""(?i)(token|auth|session|jwt|password|passwd|secret|credential|refresh|bearer|api[_-]?key|cookie)""")

    /** Token-like values kept in plain storage (Async Storage, MMKV); SecureStore is the place for them. */
    fun storage(contents: StorageService.Contents): List<Finding> {
        val out = mutableListOf<Finding>()
        val plain = contents.stores.filter { it.kind == "asyncStorage" || it.kind == "mmkv" }
        for (store in plain) {
            val flagged = store.entries.mapNotNull { e ->
                val v = e.value.orEmpty()
                val jwt = SECRETS.first { it.name == "JSON Web Token" }.regex.find(v)?.value
                val why = when {
                    jwt != null -> "a JSON Web Token (${redact(jwt)})"
                    TOKEN_KEY.containsMatchIn(e.key) && v.length >= 16 -> "a value named like a credential (${redact(v)})"
                    looksRandom(v) -> "a long random value (${redact(v)})"
                    else -> null
                }
                why?.let { e.key to it }
            }
            val where = if (store.kind == "asyncStorage") "Async Storage keeps values in plain files" else "MMKV keeps values in plain files unless the store is created with an encryptionKey"
            flagged.forEach { (key, why) ->
                out += Finding(Severity.WARNING, "Storage", Platform.BOTH, "\"$key\" in ${store.label} looks like a token",
                    "It holds $why. $where, which device backups copy and any rooted or jailbroken device can read. Keep tokens in expo-secure-store or react-native-keychain (Keychain / Keystore).")
            }
            if (flagged.isEmpty()) out += Finding(Severity.OK, "Storage", Platform.BOTH, "${store.label}: no token-like value", "${store.entries.size} key(s) checked.")
        }
        if (plain.isEmpty()) out += Finding(Severity.INFO, "Storage", Platform.BOTH, "No Async Storage or MMKV in the app", "")
        return out
    }

    /** A long string that looks like random (base64 or hex) bytes: an API key or token. */
    fun looksRandom(v: String): Boolean {
        if (v.length < 32 || v.length > 4096 || !Regex("""^[A-Za-z0-9+/=_.-]+$""").matches(v)) return false
        if (!v.any { it.isDigit() } || !v.any { it.isLetter() }) return false
        val counts = v.groupingBy { it }.eachCount().values
        val entropy = counts.sumOf { c -> val p = c.toDouble() / v.length; -p * Math.log(p) / Math.log(2.0) }
        return entropy >= 4.0
    }

    /** Requests the app made without TLS, by host (the bundler and the emulator's host address left out). */
    fun traffic(requests: List<NetworkRequest>, developmentHosts: Set<String>): List<Finding> {
        val plain = requests.mapNotNull { r ->
            val uri = runCatching { URI(r.url) }.getOrNull() ?: return@mapNotNull null
            val scheme = uri.scheme?.lowercase() ?: return@mapNotNull null
            val host = uri.host ?: return@mapNotNull null
            if (scheme != "http" && scheme != "ws") return@mapNotNull null
            if (host in developmentHosts || Regex("""^(localhost|127\.\d+\.\d+\.\d+|10\.0\.2\.2|10\.0\.3\.2|\[?::1]?)$""").matches(host)) return@mapNotNull null
            Triple(host, scheme, r)
        }
        if (requests.isEmpty()) return listOf(Finding(Severity.INFO, "Plain HTTP", Platform.BOTH, "No traffic seen yet", "Use the app (the Network tab records it), then check again."))
        if (plain.isEmpty()) return listOf(Finding(Severity.OK, "Plain HTTP", Platform.BOTH, "Every request used HTTPS", "${requests.size} request(s) seen."))
        return plain.groupBy { it.first }.map { (host, list) ->
            val example = list.first().third
            val local = PRIVATE_HOST.matches(host)
            Finding(if (local) Severity.INFO else Severity.WARNING, "Plain HTTP", Platform.BOTH, "${list.size} plain ${list.first().second.uppercase()} request(s) to $host",
                "Such as ${example.method} ${example.url.take(120)}. " + if (local) "A local network address: fine for development." else
                    "Anyone on the network can read and change them. Release builds block them unless the configuration allows plain HTTP; use https://.")
        }
    }
}
