package dev.dockside.router

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExpoRoutesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `maps route files to URL paths`() {
        assertEquals("/", ExpoRoutes.pathFromFile("index"))
        assertEquals("/explore", ExpoRoutes.pathFromFile("(tabs)/explore"))
        assertEquals("/", ExpoRoutes.pathFromFile("(tabs)/index"))
        assertEquals("/user/[id]", ExpoRoutes.pathFromFile("user/[id]"))
        assertEquals("/settings", ExpoRoutes.pathFromFile("(app)/(stack)/settings/index"))
    }

    @Test
    fun `maps focused route names to paths`() {
        assertEquals("/explore", ExpoRoutes.pathFromRouteNames(listOf("(tabs)", "explore")))
        assertEquals("/", ExpoRoutes.pathFromRouteNames(listOf("__root", "(tabs)", "index")))
        assertEquals("/user/[id]", ExpoRoutes.pathFromRouteNames(listOf("user/[id]")))
    }

    @Test
    fun `scans an app directory skipping layouts and special files`() {
        val root = temp.newFolder("app-root")
        File(root, "package.json").writeText("""{"dependencies":{"expo-router":"~6"}}""")
        val app = File(root, "src/app").apply { mkdirs() }
        listOf("_layout.tsx", "index.tsx", "+not-found.tsx", "(tabs)/_layout.tsx", "(tabs)/explore.tsx", "user/[id].tsx")
            .forEach { File(app, it).apply { parentFile.mkdirs(); writeText("") } }
        assertEquals(app, ExpoRoutes.appDirectory(root))
        assertEquals(listOf("/", "/explore", "/user/[id]"), ExpoRoutes.scan(app))
    }
}
