package dev.dockside.core

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.InMemoryKeyValueStore
import dev.dockside.core.host.InMemorySecretStore
import java.io.File
import java.nio.file.Files

/**
 * A project context with in-memory stores and the default (no IDE) bindings, for tests. Its root is a new
 * empty folder, as an IDE test project has one. Close it after.
 */
fun testContext(name: String, root: File? = Files.createTempDirectory(name).toFile()): DocksideContext =
    DocksideContext(name, root, InMemoryKeyValueStore(), InMemorySecretStore())
