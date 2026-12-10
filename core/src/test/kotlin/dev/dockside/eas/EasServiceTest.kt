package dev.dockside.eas

import dev.dockside.core.testContext
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EasServiceTest {
    private val ctx = testContext("EasServiceTest")

    @After
    fun closeContext() = ctx.close()

    @Test

    fun testParsesBuildsAndUpdates() {
        val builds = EasService.parseBuilds(EasService.jsonPart("""
            ★ eas-cli@16.0.0 is now available.
            [{"id":"b1c2d3e4-0000","platform":"IOS","status":"FINISHED","buildProfile":"development","appVersion":"1.0.0",
              "createdAt":"2026-11-20T10:00:00.000Z","artifacts":{"buildUrl":"https://expo.dev/artifacts/eas/x.tar.gz"}},
             {"id":"f0","platform":"ANDROID","status":"ERRORED","buildProfile":"preview","error":{"message":"Gradle failed"}}]
        """.trimIndent()))
        assertEquals(listOf("ios finished https://expo.dev/artifacts/eas/x.tar.gz", "android errored null"), builds.map { "${it.platform} ${it.status} ${it.artifact}" })
        assertEquals("Gradle failed", builds[1].error)
        val updates = EasService.parseUpdates(EasService.jsonPart("""{"currentPage":[{"id":"u1","group":"g1","branch":"preview","message":"Fix login","platforms":"android, ios","runtimeVersion":"1.0.0","createdAt":"2026-11-20T11:00:00Z"}]}"""))
        assertEquals(listOf("preview Fix login 1.0.0"), updates.map { "${it.branch} ${it.message} ${it.runtimeVersion}" })
        assertTrue(EasService.problem("Error: An Expo user account is required to proceed.").startsWith("Not logged in"))
    }

    @Test

    fun testProfilesFromEasJson() {
        val file = File.createTempFile("eas", ".json").apply { writeText("""{"build":{"development":{"developmentClient":true},"production":{}}}""") }
        assertEquals(listOf("development", "production"), EasService.profilesOf(file))
        file.delete()
    }

    @Test
    fun testReadsTheAccountFromWhoami() {
        assertEquals("jane", EasService.accountOf(0, "jane\njane@example.com\n"))
        assertEquals("jane", EasService.accountOf(0, "npm warn exec The following package was not found\n★ eas-cli@99 is now available.\njane\n"))
        assertNull(EasService.accountOf(1, "Not logged in\n"))
        assertNull(EasService.accountOf(0, "Not logged in\n"))
        assertNull(EasService.accountOf(0, ""))
    }

    @Test
    fun testShortensTheCliProblems() {
        assertEquals("Not logged in to Expo: run `npx eas-cli login` in a terminal, then refresh.", EasService.problem("npm warn deprecated glob\nError: build:list command failed.\nYou must be logged in to use this command. Run eas login"))
        assertEquals("The app is not linked to an EAS project: run `npx eas-cli init` (and `eas build:configure`).", EasService.problem("EAS project not configured.\nMust configure EAS project by running 'eas init' before this command can be run in non-interactive mode."))
        assertEquals("b c d e", EasService.problem("a\nb\n\nc\nd\ne"))
    }

    /** Uses the network and the real EAS CLI: this machine is not logged in to Expo. */
    @Test
    fun testReportsThatNoOneIsLoggedIn() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        ctx.settings.state.appRoot = File("../examples/expo-app").canonicalPath
        val service = EasService.getInstance(ctx)
        assertNull(runBlocking { service.whoami() })
        val builds = runBlocking { service.builds() }
        println("EAS builds without an account: $builds")
        assertTrue(builds.toString(), builds is EasService.Result.Failed && "logged in" in builds.message)
    }
}
