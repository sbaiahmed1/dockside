package dev.dockside.perf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuProfileTest {
    private fun node(id: Int, name: String, line: Int, vararg children: Int) =
        """{"id":$id,"callFrame":{"functionName":"$name","scriptId":"1","url":"${if (name.startsWith("(")) "" else "http://localhost:8081/index.bundle"}","lineNumber":$line,"columnNumber":4},"hitCount":0,"children":[${children.joinToString(",")}]}"""

    // (root) → render → layout → render (recursion) and (root) → (idle).
    private val raw = """{
        "nodes":[${node(1, "(root)", -1, 2, 5)},${node(2, "render", 10, 3)},${node(3, "layout", 20, 4)},${node(4, "render", 10)},${node(5, "(idle)", -1)}],
        "startTime":0,"endTime":40000,
        "samples":[2,3,4,4,5],
        "timeDeltas":[0,10000,5000,5000,10000]
    }"""

    private val profile = CpuProfile.parse(Json.parseToJsonElement(raw) as JsonObject, null)

    @Test
    fun `self time comes from the time until the next sample`() {
        // render 10 ms, layout 5 ms, inner render 5 + 10 ms, idle 0 (last sample).
        val render = profile.functions.first { it.frame.name == "render" }
        assertEquals(25.0, render.selfMs, 0.001)
        assertEquals(5.0, profile.functions.first { it.frame.name == "layout" }.selfMs, 0.001)
        assertEquals(40.0, profile.durationMs, 0.001)
    }

    @Test
    fun `a recursive function's total time is counted once`() {
        val render = profile.functions.first { it.frame.name == "render" }
        assertEquals(30.0, render.totalMs, 0.001)
        assertEquals(20.0, profile.functions.first { it.frame.name == "layout" }.totalMs, 0.001)
    }

    @Test
    fun `the tree adds the children's time and sorts the heaviest first`() {
        val top = profile.root.children.first()
        assertEquals("render", top.frame.name)
        assertEquals(30.0, top.totalMs, 0.001)
        assertEquals("layout", top.children.single().frame.name)
        assertEquals(30.0, profile.busyMs, 0.001)
        // Line numbers become 1-based.
        assertEquals(11, top.frame.line)
    }

    @Test
    fun `frames are mapped and classified`() {
        val mapped = CpuProfile.parse(Json.parseToJsonElement(raw) as JsonObject, null) { f ->
            if (f.name == "layout") f.copy(file = "/app/node_modules/@shopify/flash-list/src/Layout.ts", line = 3) else f
        }
        val layout = mapped.functions.first { it.frame.name == "layout" }.frame
        assertEquals("@shopify/flash-list", layout.library)
        assertTrue(CpuFrame("x", "/app/src/App.tsx", 1, 0).ours)
        assertTrue(CpuFrame("(garbage collector)", "", 0, 0).synthetic)
        val text = CpuProfiler.describe(mapped)
        assertTrue(text, text.contains("@shopify/flash-list"))
        assertTrue(text, text.contains("render → layout"))
    }

    @Test
    fun `a function sampled at several lines is one function, at its first line`() {
        // Hermes: (root) → busy at line 12 and busy at line 10 (spinning in Date.now), and an anonymous callback at two lines.
        val hermes = """{
            "nodes":[${node(1, "(root)", -1, 2, 3, 5, 6)},${node(2, "busy", 11)},${node(3, "busy", 9, 4)},${node(4, "[Native] dateNow", -1)},${node(5, "", 30)},${node(6, "", 40)}],
            "startTime":0,"endTime":60000,
            "samples":[2,4,4,3,5,6],
            "timeDeltas":[0,10000,10000,10000,10000,10000]
        }"""
        val parsed = CpuProfile.parse(Json.parseToJsonElement(hermes) as JsonObject, null)
        val busy = parsed.functions.single { it.frame.name == "busy" }
        assertEquals(10, busy.frame.line)
        assertEquals(40.0, busy.totalMs, 0.001)
        assertEquals("busy", parsed.root.children.first().frame.name)
        assertEquals(1, parsed.root.children.count { it.frame.name == "busy" })
        assertEquals(2, parsed.functions.count { it.frame.name == "" })
    }

    @Test
    fun `each frame's kind gives its colour`() {
        fun kind(name: String, file: String) = CpuFrame(name, file, 1, 0).kind
        assertEquals("ours", kind("Row", "/app/src/x.tsx"))
        assertEquals("react-native", kind("render", "/app/node_modules/react-native/Libraries/Lists/FlatList.js"))
        assertEquals("react-native", kind("x", "/app/node_modules/@react-native/virtualized-lists/Lists/VirtualizedList.js"))
        assertEquals("react", kind("beginWork", "/app/node_modules/react/cjs/react.development.js"))
        assertEquals("react", kind("workLoop", "/app/node_modules/scheduler/index.js"))
        assertEquals("library", kind("x", "/app/node_modules/@shopify/flash-list/dist/index.js"))
        assertEquals("gc", kind("(garbage collector)", ""))
        assertEquals("engine", kind("(program)", ""))
        assertEquals("other", kind("x", "http://localhost:8081/index.bundle"))
    }

    @Test
    fun `only the newest profiles are kept`() {
        val dir = java.nio.file.Files.createTempDirectory("profiles").toFile()
        repeat(25) { i -> java.io.File(dir, "p$i.cpuprofile").apply { writeText("{}"); setLastModified(1_000_000L + i * 1000) } }
        java.io.File(dir, "notes.txt").writeText("kept")
        CpuProfiler.prune(dir, 19)
        val left = dir.listFiles { f -> f.extension == "cpuprofile" }!!.map { it.name }.toSet()
        assertEquals((6..24).map { "p$it.cpuprofile" }.toSet(), left)
        assertTrue(java.io.File(dir, "notes.txt").exists())
        dir.deleteRecursively()
    }

    @Test
    fun `a Hermes profile, with idle time on its root, natives in brackets and a start at 0`() {
        val hermes = """{
            "nodes":[
              {"id":1,"callFrame":{"functionName":"[root]","url":"[root]","lineNumber":0,"columnNumber":0,"scriptId":"0"},"children":[2]},
              {"id":2,"callFrame":{"functionName":"render","url":"http://localhost:8081/index.bundle","lineNumber":10,"columnNumber":3,"scriptId":"0"},"children":[3]},
              {"id":3,"callFrame":{"functionName":"[Native] dateNow","url":"[native]","lineNumber":0,"columnNumber":0,"scriptId":"0"},"children":[]}
            ],
            "startTime":0,"endTime":472613947536,
            "samples":[1,2,3,1,1],
            "timeDeltas":[0,472609950461,4000,6000,10000]
        }"""
        val p = CpuProfile.parse(Json.parseToJsonElement(hermes) as JsonObject, null)
        // The first, life-long gap is not measured: render 4 ms, then dateNow 6 ms, idle the rest.
        assertEquals(4.0, p.functions.first { it.frame.name == "render" }.selfMs, 0.001)
        assertEquals(6.0, p.functions.first { it.frame.name == "[Native] dateNow" }.selfMs, 0.001)
        assertEquals(10.0, p.busyMs, 0.001)
        assertEquals(26.0, p.durationMs, 0.001) // 20 ms of gaps, and the last sample a typical 6 ms
        assertTrue(p.functions.none { it.frame.isRoot })
        assertTrue(p.functions.first { it.frame.name == "[Native] dateNow" }.frame.synthetic)
        // dateNow's time counts for the bundle code that called it.
        assertEquals(mapOf("(other)" to 10.0), CpuProfiler.byPackage(p.root))
    }

    @Test
    fun `samples become calls in time order, and stretches of work name who did it`() {
        val app = CpuFrame("SlowRow", "/app/src/slow.tsx", 10, 0)
        val react = CpuFrame("renderWithHooks", "/app/node_modules/react-native/Renderer.js", 5, 0)
        val native = CpuFrame("[Native] dateNow", "", 1, 0)
        val samples = listOf(
            Triple(0.0, 5.0, emptyList<CpuFrame>()),            // idle
            Triple(5.0, 10.0, listOf(react, app)),
            Triple(15.0, 10.0, listOf(react, app, native)),
            Triple(25.0, 2.0, emptyList()),                     // a pause too short to end the stretch
            Triple(27.0, 5.0, listOf(react)),
            Triple(32.0, 20.0, emptyList()),
            Triple(52.0, 4.0, listOf(react)),                   // too short to count
        )
        val spans = CpuProfile.timeline(samples)
        assertEquals(CpuSpan(0, 5.0, 25.0, react), spans[0])
        assertEquals(CpuSpan(1, 5.0, 25.0, app), spans[1])
        assertEquals(CpuSpan(2, 15.0, 25.0, native), spans[2])
        assertEquals(CpuSpan(0, 27.0, 32.0, react), spans[3])
        val busy = CpuProfile.busyStretches(samples)
        assertEquals(1, busy.size)
        assertEquals(5.0, busy[0].startMs, 0.001)
        assertEquals(32.0, busy[0].endMs, 0.001)
        // dateNow's time counts for SlowRow, which called it.
        assertEquals(app, busy[0].top)
        assertEquals(app, busy[0].ours)
    }
}
