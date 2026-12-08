package dev.dockside

import java.io.File

/**
 * The plugin was called Tandem and kept its project data (baselines, size history, tours, designs) in
 * `.tandem`. On opening a project, that folder becomes `.dockside` when there is none yet.
 */
object DataFolderMigration {
    fun migrate(root: File): Boolean {
        val old = File(root, ".tandem")
        val new = File(root, ".dockside")
        if (!old.isDirectory || new.exists()) return false
        return old.renameTo(new)
    }
}
