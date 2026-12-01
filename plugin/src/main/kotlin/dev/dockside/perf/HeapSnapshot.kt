package dev.dockside.perf

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A heap snapshot in the V8 format Hermes writes (`HeapProfiler.takeHeapSnapshot`). Only the parts
 * needed for leak finding are read: the node and edge tables (flat integer arrays) and the strings,
 * without building a JSON tree of a file that can be tens of megabytes.
 */
class HeapSnapshot private constructor(
    private val nodeFields: Int,
    private val typeOffset: Int,
    private val nameOffset: Int,
    private val idOffset: Int,
    private val sizeOffset: Int,
    private val edgeCountOffset: Int,
    private val nodeTypes: List<String>,
    private val edgeFields: Int,
    private val edgeTypeOffset: Int,
    private val edgeNameOffset: Int,
    private val edgeToOffset: Int,
    private val edgeTypes: List<String>,
    private val nodes: IntArray,
    private val edges: IntArray,
    private val strings: List<String>,
    /** Where closures were defined: node index → (script id, line, column), when the snapshot has them. */
    val locations: Map<Int, Triple<Int, Int, Int>> = emptyMap(),
) {
    val nodeCount: Int get() = nodes.size / nodeFields

    fun type(n: Int) = nodeTypes.getOrElse(nodes[n * nodeFields + typeOffset]) { "?" }
    fun name(n: Int) = strings.getOrElse(nodes[n * nodeFields + nameOffset]) { "?" }
    fun id(n: Int) = nodes[n * nodeFields + idOffset]
    fun size(n: Int) = nodes[n * nodeFields + sizeOffset]
    fun isClosure(n: Int) = type(n) == "closure"

    /** What a node is, for grouping: an object's constructor, a closure's function, or its type. */
    fun group(n: Int): String = when (val t = type(n)) {
        "object" -> name(n)
        "closure" -> "${name(n).ifEmpty { "anonymous" }}()"
        "array" -> "Array"
        "string", "concatenated string", "sliced string" -> "(string)"
        else -> "($t)"
    }

    /** Index of the first edge of each node (edges are stored node after node). */
    val metaSummary: String get() = "nodes=$nodeCount locations=${locations.size}"

    private val firstEdge: IntArray by lazy {
        val out = IntArray(nodeCount + 1)
        var e = 0
        for (n in 0 until nodeCount) {
            out[n] = e
            e += nodes[n * nodeFields + edgeCountOffset] * edgeFields
        }
        out[nodeCount] = e
        out
    }

    /** For each node, the nodes that point to it (strong edges only), as (from node, edge index). */
    private val retainers: Array<IntArray> by lazy {
        val counts = IntArray(nodeCount)
        forEachEdge { _, e, to -> if (strong(e)) counts[to]++ }
        val out = Array(nodeCount) { IntArray(counts[it] * 2) }
        val fill = IntArray(nodeCount)
        forEachEdge { from, e, to ->
            if (strong(e)) {
                out[to][fill[to]++] = from
                out[to][fill[to]++] = e
            }
        }
        out
    }

    private fun strong(e: Int) = edgeTypes.getOrElse(edges[e + edgeTypeOffset]) { "" } !in setOf("weak", "shortcut")

    private inline fun forEachEdge(action: (from: Int, edge: Int, to: Int) -> Unit) {
        for (n in 0 until nodeCount) {
            var e = firstEdge[n]
            while (e < firstEdge[n + 1]) {
                action(n, e, edges[e + edgeToOffset] / nodeFields)
                e += edgeFields
            }
        }
    }

    private fun edgeLabel(e: Int): String {
        val type = edgeTypes.getOrElse(edges[e + edgeTypeOffset]) { "" }
        val raw = edges[e + edgeNameOffset]
        return if (type == "element" || type == "hidden") "[$raw]" else strings.getOrElse(raw) { "?" }
    }

    /**
     * The shortest chain of references from a GC root to [target], as "Holder.property" steps from the
     * root down (null when it is not reachable).
     */
    fun retainerPath(target: Int, maxDepth: Int = 30): List<String>? = retainerNodes(target, maxDepth)?.map { it.second }

    /** The retainer path as (node index, step label). */
    fun retainerNodes(target: Int, maxDepth: Int = 30): List<Pair<Int, String>>? {
        val previous = IntArray(nodeCount) { -1 }
        val via = IntArray(nodeCount) { -1 }
        val queue = ArrayDeque<Int>()
        queue.add(target)
        previous[target] = target
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n == 0) break // the synthetic root
            val r = retainers[n]
            var i = 0
            while (i < r.size) {
                val from = r[i]
                if (previous[from] == -1) {
                    previous[from] = n
                    via[from] = r[i + 1]
                    queue.add(from)
                }
                i += 2
            }
        }
        if (previous[0] == -1) return null
        val path = mutableListOf<Pair<Int, String>>()
        var n = 0
        while (n != target && path.size < maxDepth) {
            val next = previous[n]
            if (n != 0 && type(n) != "synthetic") path += n to "${group(n)}.${edgeLabel(via[n])}"
            n = next
        }
        path += target to group(target)
        return path
    }

    /** Objects of each group: how many, and their own size. */
    data class Group(val name: String, val count: Int, val bytes: Long, val sample: Int)

    /** Nodes that are not in [before] (by id), grouped, largest groups first. */
    fun newSince(before: HeapSnapshot): List<Group> {
        val old = HashSet<Int>(before.nodeCount * 2)
        for (n in 0 until before.nodeCount) old.add(before.id(n))
        val groups = HashMap<String, Group>()
        for (n in 0 until nodeCount) {
            if (id(n) in old) continue
            val t = type(n)
            if (t == "synthetic" || t == "hidden" || t == "code") continue
            val g = group(n)
            val current = groups[g]
            groups[g] = if (current == null) Group(g, 1, size(n).toLong(), n) else current.copy(count = current.count + 1, bytes = current.bytes + size(n))
        }
        return groups.values.sortedByDescending { it.count }
    }

    companion object {
        fun parse(json: CharSequence): HeapSnapshot {
            val metaStart = json.indexOf("\"snapshot\"")
            val metaObjectStart = json.indexOf('{', metaStart)
            val metaEnd = matchingBrace(json, metaObjectStart)
            val snapshot = CdpClient.json.parseToJsonElement(json.subSequence(metaObjectStart, metaEnd + 1).toString()).jsonObject
            val meta = snapshot["meta"]!!.jsonObject
            val nodeFields = meta["node_fields"]!!.jsonArray.map { it.jsonPrimitive.content }
            val edgeFields = meta["edge_fields"]!!.jsonArray.map { it.jsonPrimitive.content }
            val nodeTypes = meta["node_types"]!!.jsonArray[0].jsonArray.map { it.jsonPrimitive.content }
            val edgeTypes = meta["edge_types"]!!.jsonArray[0].jsonArray.map { it.jsonPrimitive.content }
            val nodes = intArray(json, "\"nodes\"", metaEnd)
            val edges = intArray(json, "\"edges\"", metaEnd)
            val strings = stringArray(json, "\"strings\"", metaEnd)
            // V8's "locations": [object_index, script_id, line, column] per closure (0-based line and column).
            val locationFields = meta["location_fields"]?.jsonArray?.map { it.jsonPrimitive.content }
            val locations = if (locationFields != null && json.indexOf("\"locations\"", metaEnd) >= 0) {
                val raw = intArray(json, "\"locations\"", metaEnd)
                val step = locationFields.size
                val (o, sc, l, c) = listOf("object_index", "script_id", "line", "column").map { locationFields.indexOf(it) }
                (0 until raw.size / step).associate { i -> raw[i * step + o] / nodeFields.size to Triple(raw[i * step + sc], raw[i * step + l], raw[i * step + c]) }
            } else emptyMap()
            return HeapSnapshot(
                nodeFields.size, nodeFields.indexOf("type"), nodeFields.indexOf("name"), nodeFields.indexOf("id"),
                nodeFields.indexOf("self_size"), nodeFields.indexOf("edge_count"), nodeTypes,
                edgeFields.size, edgeFields.indexOf("type"), edgeFields.indexOf("name_or_index"), edgeFields.indexOf("to_node"), edgeTypes,
                nodes, edges, strings, locations,
            )
        }

        private fun matchingBrace(s: CharSequence, start: Int): Int {
            var depth = 0
            var inString = false
            var i = start
            while (i < s.length) {
                val c = s[i]
                if (inString) {
                    if (c == '\\') i++ else if (c == '"') inString = false
                } else when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> if (--depth == 0) return i
                }
                i++
            }
            error("unbalanced snapshot metadata")
        }

        private fun intArray(s: CharSequence, key: String, from: Int): IntArray {
            var i = s.indexOf('[', s.indexOf(key, from)) + 1
            var out = IntArray(1 shl 16)
            var size = 0
            var value = 0
            var inNumber = false
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9') {
                    value = value * 10 + (c - '0')
                    inNumber = true
                } else {
                    if (inNumber) {
                        if (size == out.size) out = out.copyOf(size * 2)
                        out[size++] = value
                        value = 0
                        inNumber = false
                    }
                    if (c == ']') break
                }
                i++
            }
            return out.copyOf(size)
        }

        private fun stringArray(s: CharSequence, key: String, from: Int): List<String> {
            var i = s.indexOf('[', s.indexOf(key, from)) + 1
            val out = ArrayList<String>()
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (c == ']') break
                if (c == '"') {
                    sb.setLength(0)
                    i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < s.length) {
                            i++
                            when (val e = s[i]) {
                                'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                                'u' -> { sb.append(s.subSequence(i + 1, i + 5).toString().toInt(16).toChar()); i += 4 }
                                else -> sb.append(e)
                            }
                        } else sb.append(s[i])
                        i++
                    }
                    out += sb.toString()
                }
                i++
            }
            return out
        }
    }
}
