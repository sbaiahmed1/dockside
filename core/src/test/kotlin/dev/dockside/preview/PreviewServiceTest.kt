package dev.dockside.preview

import dev.dockside.cdp.StackFrame
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PreviewServiceTest {
    private val dir = Files.createTempDirectory("previews").toFile()
    private val lab = File(dir, "lab.tsx").apply { writeText("") }

    private fun p(id: String, line: Int, file: File = lab) = RegisteredPreview(id, id, StackFrame("preview", file.path, line, 1))

    @Test
    fun `the call on the line wins over its neighbours`() {
        // One preview per line, as in a lab file: the one asked for, not the first a line away.
        val previews = listOf(p("FormLab", 337), p("ThemeCard", 338), p("StyleLab", 339))
        val canonical = lab.canonicalPath
        assertEquals("ThemeCard", PreviewService.nearest(previews, canonical, 338)?.id)
        assertEquals("FormLab", PreviewService.nearest(previews, canonical, 336)?.id)
        assertNull(PreviewService.nearest(previews, canonical, 335))
        assertNull(PreviewService.nearest(previews, File(dir, "other.tsx").canonicalPath, 338))
    }

    @Test
    fun `a default's source text becomes its value`() {
        assertEquals(JsonPrimitive("md"), DeclaredProps.literal("'md'"))
        assertEquals(JsonPrimitive("info"), DeclaredProps.literal("\"info\""))
        assertEquals(JsonPrimitive(false), DeclaredProps.literal("false"))
        assertEquals(JsonPrimitive(-2.5), DeclaredProps.literal("-2.5"))
        assertNull(DeclaredProps.literal("{}"))
        assertNull(DeclaredProps.literal("SIZE"))
    }
}
