package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** A source file of the bundle and the bytes of minified code it makes. */
@Serializable
data class BundleFile(val path: String, val bytes: Long)

/** The files left out of a package after its first [BundleProtocol.FILES], summed. */
@Serializable
data class BundleMore(val count: Int, val bytes: Long)

/**
 * A package of the bundle: "(app)" for the project's own files, "(metro runtime)" for Metro's prelude. [advice] names
 * a lighter alternative for a heavy package; [copies] counts the node_modules folders it is installed in.
 */
@Serializable
data class BundlePackage(
    val name: String,
    val bytes: Long,
    val fileCount: Int,
    val files: List<BundleFile>,
    val more: BundleMore? = null,
    val copies: Int = 1,
    val advice: String? = null,
)

/** The production bundle at [url]: its size, the bytes no source maps to, and its packages, largest first. */
@Serializable
data class BundleAnalysis(val url: String, val totalBytes: Long, val unmappedBytes: Long, val packages: List<BundlePackage>)

/** An analysis, or why there is none ([status]: the app is not running, or the build failed). */
@Serializable
data class BundleResult(val analysis: BundleAnalysis? = null, val status: String? = null)

/** What the analysis is doing now ("Building the production bundle…"), or what went wrong; null when idle. */
@Serializable
data class BundleStatus(val text: String? = null)

/** Ship → Bundle (docs/vscode/ship/bundle-analysis.md), over core's BundleService and BundleAnalyzer. */
object BundleProtocol {
    /** Files sent per package; the rest are summed in [BundlePackage.more]. */
    const val FILES = 200

    /** Builds the production bundle of the running app (same entry and platform, minified) and analyzes it. */
    val analyze = Method("bundle.analyze", EMPTY, BundleResult.serializer())

    /** The last analysis and the current status, for a view opened later. */
    val get = Method("bundle.get", EMPTY, BundleResult.serializer())

    /** The last analysis, sent whenever one finishes (from any client, the MCP tool too). */
    val analysis = Event("bundle/analysis", BundleAnalysis.serializer())
    val status = Event("bundle/status", BundleStatus.serializer())

    val all = listOf(analyze, get)
    val events = listOf(analysis, status)
}
