package dev.dockside.perf

import org.junit.Assert.assertEquals
import org.junit.Test

class HeapSnapshotTest {
    // root(0) → Window(1) .listeners → Array(2) [0] → Item(3); Item(4) only in the second snapshot.
    private fun snapshot(withNew: Boolean): String {
        val nodes = mutableListOf(
            // type, name, id, self_size, edge_count
            0, 0, 1, 0, 1,
            1, 1, 3, 100, 1,
            2, 2, 5, 16, if (withNew) 2 else 1,
            1, 3, 7, 40, 0,
        )
        val edges = mutableListOf(
            // type, name_or_index, to_node (offset into nodes)
            0, 4, 5,
            0, 5, 10,
            1, 0, 15,
        )
        if (withNew) {
            nodes += listOf(1, 3, 9, 40, 0)
            edges += listOf(1, 1, 20)
        }
        return """{"snapshot":{"meta":{"node_fields":["type","name","id","self_size","edge_count"],"node_types":[["synthetic","object","array"]],
            "edge_fields":["type","name_or_index","to_node"],"edge_types":[["property","element"]]},"node_count":${nodes.size / 5}},
            "nodes":${nodes},"edges":${edges},"strings":["(GC roots)","Window","","Item","window","listeners"]}"""
    }

    @Test
    fun `finds new objects and what holds them`() {
        val before = HeapSnapshot.parse(snapshot(false))
        val after = HeapSnapshot.parse(snapshot(true))
        assertEquals(5, after.nodeCount)
        val growth = after.newSince(before)
        assertEquals(listOf("Item" to 1), growth.map { it.name to it.count })
        assertEquals(listOf("Window.listeners", "Array.[1]", "Item"), after.retainerPath(growth.single().sample))
    }
}
