package dev.dockside.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.tree.DefaultMutableTreeNode

class JsonTreeTest : BasePlatformTestCase() {
    private fun rows(tree: JsonTree): List<String> {
        val texts = ArrayList<String>()
        for (row in 0 until tree.rowCount) {
            val node = tree.getPathForRow(row).lastPathComponent as DefaultMutableTreeNode
            val c = tree.cellRenderer.getTreeCellRendererComponent(tree, node, false, tree.isExpanded(row), node.isLeaf, row, false)
            texts += (c as com.intellij.ui.SimpleColoredComponent).getCharSequence(false).toString()
        }
        return texts
    }

    fun testRendersKeysValuesAndSummaries() {
        val tree = JsonTree()
        tree.show(JsonTree.parse("""{"counter":{"value":3},"list":[1,2,3],"fn":{"__dockside":"ƒ add()"},"name":"Ada"}"""))
        assertEquals(listOf("counter: { value: 3 }", "list: [ 1, 2, 3 ]  3 items", "fn: ƒ add()", "name: \"Ada\""), rows(tree))
    }

    fun testKeepsFoldsForTheNextStateAndRevealsAPath() {
        val tree = JsonTree()
        tree.show(JsonTree.parse("""{"clients":{"list":[{"name":"Ada"}],"selected":null},"ui":{"theme":"light"}}"""))
        tree.reveal(listOf("clients", "list", "[0]"))
        tree.show(JsonTree.parse("""{"clients":{"list":[{"name":"Ada"},{"name":"Grace"}],"selected":1},"ui":{"theme":"light"}}"""))
        assertEquals(listOf("clients: {2 keys}", "list: [2 items]", "0: { name: \"Ada\" }", "1: { name: \"Grace\" }", "selected: 1", "ui: { theme: \"light\" }"), rows(tree))
        // Another store: its folds start again (a lone key is unfolded).
        tree.show(JsonTree.parse("""{"clients":{"list":[]},"ui":{"theme":"dark"}}"""), keepFolds = false)
        assertEquals(listOf("clients: { list: [] }", "ui: { theme: \"dark\" }"), rows(tree))
    }

    fun testHeadersShowTextWithoutQuotesAndOpenSections() {
        val tree = JsonTree(plainStrings = true, unfoldDepth = 1)
        tree.show(JsonTree.parse("""{"General":{"Request URL":"https://api.example.com/clients"},"Response Headers (1)":{"content-type":"application/json"}}"""))
        assertEquals(listOf("General: {1 key}", "Request URL: https://api.example.com/clients", "Response Headers (1): {1 key}", "content-type: application/json"), rows(tree))
    }

    fun testFormBodiesAreFields() {
        assertEquals("""{"user":"ada","remember":"true","next":"/home"}""", BodyView.formFields("user=ada&remember=true&next=%2Fhome").toString())
        assertNull(BodyView.formFields("not a form"))
    }
}
