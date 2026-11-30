package dev.dockside

import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class DataFolderMigrationTest {
    @Test
    fun movesTheOldFolderOnce() {
        val root = Files.createTempDirectory("dockside-migrate").toFile()
        java.io.File(root, ".tandem/size").mkdirs()
        java.io.File(root, ".tandem/size/ios.json").writeText("[]")
        assertTrue(DataFolderMigration.migrate(root))
        assertEquals("[]", java.io.File(root, ".dockside/size/ios.json").readText())
        assertFalse(java.io.File(root, ".tandem").exists())
        // Both present: nothing is touched.
        java.io.File(root, ".tandem").mkdirs()
        assertFalse(DataFolderMigration.migrate(root))
        assertTrue(java.io.File(root, ".tandem").exists())
        root.deleteRecursively()
    }
}
