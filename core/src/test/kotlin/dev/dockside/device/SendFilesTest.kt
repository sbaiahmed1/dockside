package dev.dockside.device

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SendFilesTest {
    @Test
    fun `tells photos, videos and contacts from other files`() {
        assertEquals(
            listOf(SendFiles.Kind.PHOTO, SendFiles.Kind.VIDEO, SendFiles.Kind.CONTACT, SendFiles.Kind.OTHER, SendFiles.Kind.OTHER),
            listOf("a.b.HEIC", "clip.mov", "ada.vcf", "report.pdf", "png").map(SendFiles::kind),
        )
    }

    @Test
    fun `keeps only a live photo together`() {
        val files = listOf("live.heic", "live.mov", "a.png", "a.jpg", "b.png", "b.mp4", "b.vcf").map(::File)
        assertEquals(listOf(listOf("live.heic", "live.mov"), listOf("a.png"), listOf("a.jpg"), listOf("b.png"), listOf("b.mp4"), listOf("b.vcf")), SendFiles.together(files).map { it.map(File::getName) })
    }

    @Test
    fun `knows whether Android indexed a file`() {
        val answers = listOf("STREAM=content://media/external/images/media/31", "STREAM=Supplier{VAL_PARCELABLE@64+144}", "STREAM=null").map { "Result: Bundle[{android.intent.extra.$it}]" }
        assertEquals(listOf(true, true, false, false), (answers + "Error while accessing provider:media").map(SendFiles::isIndexed))
    }

    @Test
    fun `never takes the name of a file that is there`() {
        val there = setOf("a.pdf", "a 2.pdf", "notes", ".env")
        assertEquals(listOf("b.pdf", "a 3.pdf", "notes 2", ".env 2"), listOf("b.pdf", "a.pdf", "notes", ".env").map { SendFiles.freeName(it, there::contains) })
    }

    @Test
    fun `says where each file went`() {
        assertEquals("Added cat.png to Photos.", SendFiles.summary(listOf(File("/x/cat.png") to "Photos")))
        assertEquals("Added a.png, b.png to Pictures; c.pdf to Download.", SendFiles.summary(listOf(File("a.png") to "Pictures", File("c.pdf") to "Download", File("b.png") to "Pictures")))
        assertEquals("Added 4 files to Photos.", SendFiles.summary((1..4).map { File("$it.png") to "Photos" }))
    }
}
