package dev.dockside.project

import dev.dockside.core.testContext
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlavorsTest {
    private val ctx = testContext("FlavorsTest")

    @After
    fun closeContext() = ctx.close()

    private fun app(vararg files: Pair<String, String>): File {
        val root = Files.createTempDirectory("flavors").toFile()
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    /** The pattern of an app with environments: a typed variable switched on in app.config.ts, set by scripts and fastlane. */
    @Test
    fun testAConfigSwitchOnAnEnvironmentVariable() {
        val root = app(
            "app.config.ts" to """
                import { ConfigContext, ExpoConfig } from 'expo/config';
                type AppEnv = 'int' | 'qua' | 'prd';
                export default ({ config }: ConfigContext): ExpoConfig => {
                  let bundleId: string;
                  // process.env.NOT_READ_HERE is a comment
                  const appEnv = (process.env.APP_ENV as AppEnv) ?? 'prd';
                  switch (appEnv) {
                    case 'int': bundleId = 'com.example.int'; break;
                    case 'qua': bundleId = 'com.example.qua'; break;
                    default: bundleId = 'com.example'; break;
                  }
                  const secret = process.env.API_SECRET ?? '';
                  return { ...config, name: 'App', ios: { bundleIdentifier: bundleId } };
                };
            """.trimIndent(),
            "package.json" to """{"scripts": {
                "start": "expo start",
                "start:int": "WITH_DEVTOOLS=true APP_ENV=int expo start",
                "run:ios:qua": "APP_ENV=qua expo run:ios --device",
                "prebuild:android:prd": "APP_ENV=prd expo prebuild --clean --platform android",
                "lint": "eslint ."
            }}""",
            ".env" to "API_SECRET=x",
            "fastlane/.env.int" to "APP_ENV = \"int\"",
            "fastlane/.env.qua" to "APP_ENV = \"qua\"",
        )
        val flavors = FlavorDetector.detect(root)!!
        assertEquals("APP_ENV", flavors.variable)
        assertEquals(listOf("int", "qua", "prd"), flavors.flavors.map { it.name })
        assertEquals("prd", flavors.default)
        assertEquals(mapOf("APP_ENV" to "int"), flavors.named("int")!!.env)
        assertEquals(listOf("app.config.ts", "package.json", "fastlane/.env.int", "fastlane/.env.qua"), flavors.sources)
    }

    @Test

    fun testScriptsAloneWithCrossEnvAndComparisonsInAJsConfig() {
        val root = app(
            "app.config.js" to """
                const IS_DEV = process.env['APP_VARIANT'] === 'development';
                const IS_PREVIEW = process.env.APP_VARIANT === "preview";
                module.exports = { name: IS_DEV ? 'App (Dev)' : IS_PREVIEW ? 'App (Preview)' : 'App' };
            """.trimIndent(),
            "package.json" to """{"scripts": {"ios:dev": "cross-env APP_VARIANT=development npx expo run:ios", "ios:prod": "APP_VARIANT=production expo run:ios"}}""",
        )
        val flavors = FlavorDetector.detect(root)!!
        assertEquals("APP_VARIANT", flavors.variable)
        assertEquals(listOf("development", "preview", "production"), flavors.flavors.map { it.name })
        assertNull(flavors.default)
    }

    @Test

    fun testEasProfilesWithTheirOwnEnvironmentsWhenNoVariableIsSwitched() {
        val root = app(
            "app.json" to """{"expo": {"name": "App"}}""",
            "eas.json" to """{"build": {
                "development": {"developmentClient": true, "env": {"API_URL": "https://dev.example.com"}},
                "production": {"env": {"API_URL": "https://example.com"}},
                "base": {}
            }}""",
        )
        val flavors = FlavorDetector.detect(root)!!
        assertNull(flavors.variable)
        assertEquals(listOf("development", "production"), flavors.flavors.map { it.name })
        assertEquals(mapOf("API_URL" to "https://dev.example.com"), flavors.named("development")!!.env)
    }

    @Test

    fun testNoFlavoursInAPlainApp() {
        val root = app(
            "app.json" to """{"expo": {"name": "App", "ios": {"bundleIdentifier": "com.example"}}}""",
            "package.json" to """{"scripts": {"start": "expo start", "ios": "EXPO_NO_TELEMETRY=1 expo run:ios"}}""",
            ".env.local" to "APP_ENV=dev",
        )
        assertNull(FlavorDetector.detect(root))
    }

    @Test

    fun testTheAndroidSuffixAPluginAddsIsPartOfTheInstalledPackage() {
        val gradle = """
            android {
                namespace 'com.example'
                defaultConfig {
                    applicationId 'com.example'
                    applicationIdSuffix ".int"
                    versionCode 1
                }
                buildTypes { debug { applicationIdSuffix ".debug" } }
            }
        """.trimIndent()
        assertEquals("com.example.int", AppIdentityResolver.parseApplicationId(gradle))
        assertEquals(".int", AppIdentityResolver.parseApplicationIdSuffix(gradle))
        assertNull(AppIdentityResolver.parseApplicationIdSuffix("android { defaultConfig { applicationId 'a' } buildTypes { debug { applicationIdSuffix '.debug' } } }"))
    }

    @Test

    fun testTheSlugAndTheFirstOfSeveralSchemesAreRead() {
        val identity = AppIdentityResolver.parseExpoConfig("""{"name":"OneApp INT","slug":"beauty-advisor","scheme":["beautyadvisor","com.example.login"],"ios":{"bundleIdentifier":"com.example.int"}}""")!!
        assertEquals("beauty-advisor", identity.slug)
        assertEquals("beautyadvisor", identity.scheme)
        assertEquals("com.example.int", identity.iosBundleId)
    }

    @Test

    fun testChoosingAFlavourAndTheListTheMcpToolReturns() {
        val root = app(
            "package.json" to """{"dependencies": {"react-native": "0.88.1", "expo": "58.0.0"},
                "scripts": {"ios:int": "APP_ENV=int expo run:ios", "ios:prd": "APP_ENV=prd expo run:ios"}}""",
            "app.config.ts" to "type AppEnv = 'int' | 'prd';\nconst env = (process.env.APP_ENV as AppEnv) ?? 'prd';\nexport default { name: env };",
        )
        ctx.settings.state.appRoot = root.path
        val service = FlavorService.getInstance(ctx)
        kotlinx.coroutines.runBlocking { service.refresh() }
        assertEquals("prd", service.current()!!.name)

        assertEquals("int", kotlinx.coroutines.runBlocking { service.choose("INT") }.name)
        assertEquals(mapOf("APP_ENV" to "int"), service.env())
        assertEquals("int", ctx.kv.get("dockside.flavor"))
        assertEquals("", ctx.settings.state.flavor)
        assertEquals(
            "Variable APP_ENV, default prd; found in app.config.ts, package.json.\nint\tAPP_ENV=int\tselected\nprd\tAPP_ENV=prd\tdefault",
            FlavorService.describe(service.flavors.value, service.selectedName.value),
        )
        val unknown = runCatching { kotlinx.coroutines.runBlocking { service.choose("staging") } }.exceptionOrNull()
        assertEquals("No flavour staging. Flavours: int, prd.", unknown?.message)
        assertEquals("int", service.current()!!.name)
        assertTrue(FlavorService.describe(null, null).startsWith("This app has no flavours"))
    }

    /** DOCKSIDE_FLAVOR_ROOT=<app folder>: prints what is found in a real app (read only). */
    @Test
    fun testRealProject() {
        val path = System.getenv("DOCKSIDE_FLAVOR_ROOT") ?: return
        println("FLAVORS ${FlavorDetector.detect(File(path))}")
    }
}
