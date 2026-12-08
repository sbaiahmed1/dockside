package dev.dockside.l10n

import dev.dockside.l10n.Translations.Problem
import junit.framework.TestCase
import java.io.File

class TranslationsTest : TestCase() {
    private lateinit var root: File

    override fun setUp() {
        root = kotlin.io.path.createTempDirectory("dockside-l10n").toFile()
    }

    override fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(path: String, text: String) = File(root, path).also { it.parentFile.mkdirs(); it.writeText(text.trimIndent() + "\n") }

    private fun edit(catalog: Translations.Catalog, code: String, key: String, value: String, raw: Boolean = false): String {
        val file = catalog.language(code)!!.file
        val e = Translations.setValue(catalog, code, key, value, file.readText(), raw)
        file.writeText(Translations.apply(file.readText(), e))
        return file.readText()
    }

    private fun only(format: Translations.Format) = Translations.scan(root).single { it.format == format }

    fun testJsonCatalogsChecksAndUsage() {
        write("src/i18n/locales/en.json", """
            {
              "home": {
                "title": "Welcome",
                "greeting": "Hello, {{name}}!",
                "count": "{{count}} items"
              },
              "save": "Save",
              "legacy": "Old text"
            }
        """)
        write("src/i18n/locales/fr.json", """
            {
              "home": {
                "title": "Bienvenue",
                "greeting": "Bonjour, {{nom}} !",
                "count": ""
              }
            }
        """)
        write("src/i18n/locales/de.json", """{ "home": { "title": "Welcome", "greeting": "Hallo, {{name}}!", "count": "{{count}} Elemente", "extra": "Zusatz" }, "save": "Speichern", "legacy": "Alt" }""")
        // Not catalogs: other JSON, and code.
        write("package.json", """{ "name": "app" }""")
        write("src/screens/Home.tsx", """
            export function Home() {
              const { t } = useTranslation();
              return <Text>{t('home.title')} {t("home.greeting", { name })} {t(`home.${'$'}{kind}`)} {i18n.t('common:save')}</Text>;
            }
        """)
        val catalogs = Translations.scan(root)
        val c = catalogs.single()
        assertEquals(Translations.Format.JSON, c.format)
        assertEquals("src/i18n/locales/*.json", c.name)
        assertEquals(listOf("en", "de", "fr"), c.languages.map { it.code })
        assertEquals("en", c.source)
        assertEquals(listOf("home.title", "home.greeting", "home.count", "save", "legacy", "home.extra"), c.keys)

        assertEquals(Problem.SAME_AS_SOURCE, Translations.problem(c, "home.title", "de"))
        assertNull(Translations.problem(c, "home.title", "fr"))
        assertEquals(Problem.PLACEHOLDERS, Translations.problem(c, "home.greeting", "fr"))
        assertEquals(Problem.EMPTY, Translations.problem(c, "home.count", "fr"))
        assertEquals(Problem.MISSING, Translations.problem(c, "save", "fr"))
        assertEquals(Problem.NOT_IN_SOURCE, Translations.problem(c, "home.extra", "de"))
        assertEquals(Problem.MISSING, Translations.problem(c, "home.extra", "en"))

        val usage = Translations.usage(root, catalogs)
        // Keys under home. may be built at run time (`home.${…}`): counted as used.
        assertEquals(setOf("legacy"), Translations.unused(c, usage))

        // Edits keep the file's formatting: a value replaced, a key added after its predecessor, a key in a new object.
        assertTrue(edit(c, "fr", "home.count", "{{count}} éléments").contains("\"count\": \"{{count}} éléments\""))
        val fr = edit(Translations.scan(root).single(), "fr", "save", "Enregistrer")
        assertEquals(
            """
            {
              "home": {
                "title": "Bienvenue",
                "greeting": "Bonjour, {{nom}} !",
                "count": "{{count}} éléments"
              },
              "save": "Enregistrer"
            }
            """.trimIndent() + "\n",
            fr,
        )
        val fr2 = edit(Translations.scan(root).single(), "fr", "settings.title", "Réglages \"avancés\"")
        assertTrue(fr2, fr2.contains("\"save\": \"Enregistrer\",\n  \"settings\": {\n    \"title\": \"Réglages \\\"avancés\\\"\"\n  }\n}"))
        assertEquals("Réglages \"avancés\"", Translations.scan(root).single().language("fr")!!.entries["settings.title"]!!.value)
    }

    fun testCatalogsWrittenInCode() {
        write("src/i18n/catalogs/onboarding.ts", """
            import { defineStrings } from '../defineStrings';

            // French says "l’allemand" but "le japonais".
            const frenchWithArticle = (code: string) => /^[aeiouéh]/.test(code) ? `l’${'$'}{code}` : `le ${'$'}{code}`;

            type Shape = { en: { a: string }; fr: { a: string } };

            /** The onboarding steps. */
            export const onboardingStrings = defineStrings({
              en: {
                // Welcome
                greeting: 'Hallo! I’m Diana.',
                getStarted: "Get started",
                position: (index: number, count: number) => `${'$'}{index} of ${'$'}{count}`,
                note: `Plain template`,
              },
              fr: {
                greeting: 'Salut ! Je suis Diana.',
                position: (index: number, count: number) => `${'$'}{index} sur ${'$'}{count}`,
                note: `Modèle simple`,
              },
              'pt-BR': { greeting: 'Olá! Sou a Diana.', getStarted: 'Começar', position: (i: number, n: number) => `${'$'}{i} de ${'$'}{n}`, note: 'Modelo' },
            });

            export const settings = { en: { retries: 3 }, fr: { retries: 3 } };
        """)
        write("src/app/welcome.tsx", """
            const strings = useStrings(onboardingStrings);
            return <Text>{strings.greeting}{strings.position(1, 3)}{strings?.note}</Text>;
        """)
        val catalogs = Translations.scan(root)
        val c = catalogs.single()
        assertEquals(Translations.Format.CODE, c.format)
        assertTrue(c.name, c.name.startsWith("onboardingStrings  (src/i18n/catalogs/onboarding.ts)"))
        assertEquals(listOf("en", "fr", "pt-BR"), c.languages.map { it.code })
        val en = c.language("en")!!
        assertEquals("Hallo! I’m Diana.", en.entries["greeting"]!!.value)
        assertEquals(Translations.Kind.CODE, en.entries["position"]!!.kind)
        assertEquals(Translations.Kind.TEXT, en.entries["note"]!!.kind)
        assertEquals(12, en.entries["greeting"]!!.line)
        assertEquals(Problem.MISSING, Translations.problem(c, "getStarted", "fr"))
        assertNull("functions are not compared", Translations.problem(c, "position", "fr"))
        assertEquals(setOf("getStarted"), Translations.unused(c, Translations.usage(root, catalogs)))

        // Added after "greeting" (its predecessor in English), in the file's quote style, with the trailing comma.
        val text = edit(c, "fr", "getStarted", "C’est parti")
        assertTrue(text, text.contains("    greeting: 'Salut ! Je suis Diana.',\n    getStarted: 'C’est parti',\n    position:"))
        // A function edited as code.
        val fn = edit(Translations.scan(root).single(), "fr", "position", "(index: number, count: number) => `${'$'}{index}/${'$'}{count}`", raw = true)
        assertTrue(fn.contains("position: (index: number, count: number) => `${'$'}{index}/${'$'}{count}`,"))
        // A value with the file's quote inside.
        val quoted = edit(Translations.scan(root).single(), "pt-BR", "greeting", "Olá! It's me")
        assertTrue(quoted, quoted.contains("greeting: 'Olá! It\\'s me'"))
        assertEquals("Olá! It's me", Translations.scan(root).single().language("pt-BR")!!.entries["greeting"]!!.value)
    }

    fun testNativeStringFiles() {
        write("ios/App/en.lproj/Localizable.strings", """
            /* The title */
            "title" = "Welcome";
            "line" = "One\nTwo \"quoted\"";
        """)
        write("ios/App/fr.lproj/Localizable.strings", """"title" = "Bienvenue";""")
        write("android/app/src/main/res/values/strings.xml", """
            <resources>
                <string name="app_name" translatable="false">Diana</string>
                <string name="welcome">Welcome, %1${'$'}s</string>
                <!-- <string name="old">Old</string> -->
                <string name="empty"/>
            </resources>
        """)
        write("android/app/src/main/res/values-fr/strings.xml", """
            <resources>
                <string name="welcome">Bienvenue, %s</string>
            </resources>
        """)
        write("android/app/src/main/res/values-night/strings.xml", "<resources/>")
        write("android/app/src/main/res/values-pt-rBR/strings.xml", """
            <resources>
                <string name="welcome">"Bem-vindo, %1${'$'}s"</string>
                <string name="empty">Vazio</string>
            </resources>
        """)

        val apple = only(Translations.Format.APPLE)
        assertEquals("ios/App/*.lproj/Localizable.strings", apple.name)
        assertEquals("One\nTwo \"quoted\"", apple.language("en")!!.entries["line"]!!.value)
        assertEquals(Problem.MISSING, Translations.problem(apple, "line", "fr"))
        val strings = edit(apple, "fr", "line", "Un\nDeux")
        assertEquals("\"title\" = \"Bienvenue\";\n\"line\" = \"Un\\nDeux\";\n", strings)

        val android = only(Translations.Format.ANDROID)
        assertEquals(listOf("default", "fr", "pt-BR"), android.languages.map { it.code })
        assertEquals(listOf("app_name", "welcome", "empty"), android.keys)
        assertNull("translatable=false", Translations.problem(android, "app_name", "fr"))
        assertEquals(Problem.PLACEHOLDERS, Translations.problem(android, "welcome", "fr"))
        assertNull("quotes around the whole text are Android's", Translations.problem(android, "welcome", "pt-BR"))
        assertEquals(Problem.EMPTY, Translations.problem(android, "empty", "default"))
        val xml = edit(android, "fr", "empty", "Vide l'été & co")
        assertTrue(xml, xml.contains("    <string name=\"welcome\">Bienvenue, %s</string>\n    <string name=\"empty\">Vide l\\'été &amp; co</string>\n</resources>"))
        val filled = edit(only(Translations.Format.ANDROID), "default", "empty", "Empty")
        assertTrue(filled, filled.contains("<string name=\"empty\">Empty</string>"))
    }

    fun testPlaceholdersAndScreenMatches() {
        assertEquals(listOf("{{name}}"), Translations.placeholders("Hi {{ name }}"))
        assertEquals(listOf("{count}"), Translations.placeholders("{count, plural, one {# item} other {# items}}"))
        assertEquals(listOf("%1\$s", "%d"), Translations.placeholders("%1\$s has %d"))
        assertEquals(listOf("%s"), Translations.placeholders("Hello %@"))
        write("locales/en.json", """{ "hello": "Hello, {{name}}!", "save": "Save" }""")
        write("locales/fr.json", """{ "hello": "Bonjour, {{name}} !", "save": "Enregistrer" }""")
        val matches = Translations.onScreen(Translations.scan(root), listOf("Bonjour, Ada !", "Enregistrer", "Something else"))
        assertEquals(setOf("hello/fr", "save/fr"), matches.map { "${it.key}/${it.language}" }.toSet())
    }

    /** DOCKSIDE_L10N_ROOT=<project>: prints what a real project's catalogs give (nothing is changed). */
    fun testRealProject() {
        val path = System.getenv("DOCKSIDE_L10N_ROOT") ?: return
        val project = File(path)
        if (project.isFile) {
            // One file: how each language object parses.
            val text = project.readText()
            val parents = Translations.Lexer(text).braceParents()
            Regex("""(?<![\w$.])(['"]?)([a-z]{2})\1\s*:\s*\{""").findAll(text).forEach { m ->
                val open = m.range.last
                val result = runCatching { Translations.ObjectReader(text, false).read(open).entries.size }
                println("${m.groupValues[2]} at line ${Translations.lineAt(text, open)}: parent ${parents[open]?.let { Translations.lineAt(text, it) }}, $result")
            }
            return
        }
        val started = System.currentTimeMillis()
        val catalogs = Translations.scan(project)
        val usage = Translations.usage(project, catalogs)
        println("Scanned in ${System.currentTimeMillis() - started} ms: ${catalogs.size} catalogs")
        for (c in catalogs) {
            val unused = Translations.unused(c, usage)
            val s = Translations.summary(c, unused)
            println("${c.format.label} | ${c.name} | ${c.languages.joinToString { "${it.code}:${it.entries.size}" }} | ${s.problems} | unused ${unused.take(5)}${if (unused.size > 5) "…" else ""}")
            for (key in c.keys) for (l in c.languages) Translations.problem(c, key, l.code)?.let { p ->
                if (p != Problem.MISSING || l.code != c.source) println("    ${l.code} $key: ${p.label}: ${l.entries[key]?.value?.take(80)} | src: ${c.sourceLanguage?.entries?.get(key)?.value?.take(80)}")
            }
        }
    }
}
