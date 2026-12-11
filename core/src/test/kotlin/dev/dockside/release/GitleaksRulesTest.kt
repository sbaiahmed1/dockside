package dev.dockside.release

import dev.dockside.release.Finding.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitleaksRulesTest {
    /**
     * Keys in the providers' formats, made up when the test runs: the repository holds no string that
     * a secret scanner (GitHub's push protection included) would take for a real key.
     */
    private var seed = 20261203L
    private fun random(chars: String, n: Int) = buildString {
        repeat(n) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            append(chars[((seed ushr 33) % chars.length).toInt()])
        }
    }
    private val lower = "abcdefghijklmnopqrstuvwxyz0123456789"
    private val hex = "0123456789abcdef"
    private val upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val alnum = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    @Test
    fun `the shipped rules all compile and leave out what does not fit an app`() {
        val rules = GitleaksRules.shipped
        assertEquals("v8.30.1", rules.version)
        assertEquals(emptyList<String>(), rules.skipped)
        assertTrue("${rules.rules.size} rules", rules.rules.size >= 200)
        val ids = rules.rules.map { it.id }.toSet()
        assertTrue((GitleaksRules.LEFT_OUT + GitleaksRules.IDENTIFIERS).none { it in ids })
        assertTrue("npm-access-token" in ids && "shopify-access-token" in ids && "sentry-user-token" in ids)
    }

    @Test
    fun `finds keys of providers Dockside has no pattern for`() {
        val npm = "npm_" + random(lower, 36)
        val shopify = "shpat_" + random(hex, 32)
        val digitalOcean = "dop_v1_" + random(hex, 64)
        val sentry = "sntryu_" + random(hex, 64)
        val huggingFace = "hf_" + random(letters, 34)
        val code = """
            const npmToken = "$npm";
            export const shopify = { token: '$shopify' };
            const DO = "$digitalOcean"
            sentry.init({ authToken: "$sentry" })
            const hf = `$huggingFace`;
        """.trimIndent()
        val hits = SecurityChecks.findSecrets(code, "src/config.ts")
        assertEquals(listOf("npm access token", "Shopify access token", "DigitalOcean PAT", "Sentry user token", "Hugging Face access token"), hits.map { it.pattern.name })
        assertEquals(listOf(npm, shopify, digitalOcean, sentry, huggingFace), hits.map { it.value })
        assertTrue(hits.all { it.pattern.severity == Severity.ERROR })
        assertTrue(hits[0].pattern.advice, hits[0].pattern.advice.endsWith("(gitleaks rule npm-access-token)"))
        // Offsets point at the key itself (the bundle check traces them to a source line).
        assertEquals(code.indexOf(npm), hits[0].offset)
    }

    @Test
    fun `keys meant for apps are warnings with advice, identifiers are not reported`() {
        val mapbox = "pk." + random(lower, 60) + "." + random(lower, 22)
        val hits = SecurityChecks.findSecrets("""const MAPBOX_TOKEN = "$mapbox";""")
        assertEquals(1, hits.size)
        assertEquals("Mapbox API token", hits[0].pattern.name)
        assertEquals(Severity.WARNING, hits[0].pattern.severity)
        assertTrue(hits[0].pattern.advice.contains("restrict"))
    }

    @Test
    fun `Dockside's own patterns win where both find the same key`() {
        val aws = "AKIA" + random(upper, 16)
        val github = "ghp_" + random(alnum, 36)
        val hits = SecurityChecks.findSecrets("""const a = "$aws"; const g = "$github";""")
        assertEquals(listOf("AWS access key", "GitHub token"), hits.map { it.pattern.name })
    }

    @Test
    fun `placeholders and low-entropy values are not secrets`() {
        val hits = SecurityChecks.findSecrets("""const a = "npm_${"a".repeat(36)}"; const b = "shpat_${"0".repeat(32)}";""")
        assertEquals(emptyList<String>(), hits.map { it.pattern.name })
    }

    @Test
    fun `allowlists work as in gitleaks, by secret, match or line, any or all`() {
        val set = GitleaksRules.load(
            """
            {"version":"test","allowlist":{"regexes":[],"stopwords":["example"]},"rules":[
              {"id":"demo-token","description":"","regex":"\\b(dmo_[a-z0-9]{8})\\b","keywords":["dmo_"],"allowlists":[
                {"regexTarget":"line","regexes":["fixture"],"stopwords":[],"paths":[]},
                {"condition":"AND","regexes":["^dmo_0"],"stopwords":[],"paths":["(?:^|/)test/"]}
              ]},
              {"id":"posix-token","description":"","regex":"\\bpsx_[[:alnum:]]{6}\\b","keywords":[],"allowlists":[]}
            ]}
            """.trimIndent(),
        )
        fun ids(text: String, path: String? = null) = set.find(text, path).map { it.secret }
        assertEquals(listOf("dmo_ab12cd34"), ids("""key = "dmo_ab12cd34""""))
        assertEquals(emptyList<String>(), ids("""key = "dmo_ab12cd34" // fixture"""))
        assertEquals(emptyList<String>(), ids("""key = "dmo_example1""""))
        // AND: both the secret's regex and the path must match.
        assertEquals(listOf("dmo_0b12cd34"), ids("""k = "dmo_0b12cd34"""", "src/a.ts"))
        assertEquals(emptyList<String>(), ids("""k = "dmo_0b12cd34"""", "src/test/a.ts"))
        // The optional characters before a keyword are not needed to find the secret.
        assertEquals("(?i)(?:mapbox)x", GitleaksRules.withoutLeadingContext("(?i)[\\w.-]{0,50}?(?:mapbox)x"))
        assertEquals("(?:a)[\\w.-]{0,50}?", GitleaksRules.withoutLeadingContext("(?:a)[\\w.-]{0,50}?"))
        // POSIX classes from Go's syntax.
        assertEquals(listOf("psx_Ab12Cd"), ids("x psx_Ab12Cd y"))
    }

    @Test
    fun `a production-sized bundle is checked in reasonable time`() {
        val words = listOf("token", "key", "api", "auth", "secret", "config", "function", "return", "const", "value", "mapbox", "telegram", "stripe", "user", "client")
        val bundle = StringBuilder()
        while (bundle.length < 4_000_000) {
            bundle.append("var ").append(words[(bundle.length / 7) % words.size]).append(random(letters, 6)).append("=\"").append(random(alnum, 20)).append("\";")
        }
        val started = System.nanoTime()
        SecurityChecks.findSecrets(bundle.toString())
        val seconds = (System.nanoTime() - started) / 1e9
        println("4 MB bundle checked in %.1f s".format(seconds))
        // A shared CI runner, busy with other jobs, is several times slower than a developer's Mac.
        val budget = if (System.getenv("CI") == "true") 40 else 10
        assertTrue("took $seconds s (budget $budget s)", seconds < budget)
    }
}
