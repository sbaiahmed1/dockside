package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** A `preview(…)` call the running app registered; [location] is the call in the project (1-based line). */
@Serializable
data class Preview(val id: String, val title: String, val location: SourceLocation? = null)

/** The app's previews, newest registration per call; [note] says why there are none. */
@Serializable
data class Previews(val previews: List<Preview>, val note: String? = null)

/** The `preview(…)` call at [line] (1-based) of [file]. */
@Serializable
data class PreviewAt(val file: String, val line: Int)

@Serializable
data class PreviewId(val id: String)

/** [message]: why the preview was not shown. */
@Serializable
data class PreviewShown(val shown: Boolean, val message: String? = null)

/**
 * One prop of the preview's component. [type]: boolean, number, string, function or object; [set]: the preview's
 * element sets it (else it is only declared and [value] is its default, or null); [choices]: a union of strings.
 */
@Serializable
data class PreviewProp(
    val name: String,
    val type: String,
    val editable: Boolean,
    val value: JsonElement,
    val set: Boolean,
    val choices: List<String> = emptyList(),
)

@Serializable
data class PreviewProps(val props: List<PreviewProp>)

/** New values of props, by name; null puts back the element's own value. */
@Serializable
data class SetPreviewProps(val id: String, val values: Map<String, JsonElement>)

/** The matrix: [image] is a PNG of the shots side by side (absent when stopped or nothing was captured). */
@Serializable
data class PreviewMatrix(val image: String? = null, val shots: List<String> = emptyList(), val stopped: Boolean = false)

/** Previews to capture (all when absent). */
@Serializable
data class PreviewIds(val ids: List<String>? = null)

@Serializable
data class BaselineSaved(val saved: Int, val dir: String? = null, val stopped: Boolean = false)

/**
 * How a preview compares with its baseline picture: [changedShare] of the pixels differ; [diffImage] is a PNG of
 * the new picture with the changes in red; [problem] why it could not be captured.
 */
@Serializable
data class PreviewComparison(
    val preview: String,
    val changedShare: Double,
    val changed: Boolean,
    val baselineMissing: Boolean = false,
    val problem: String? = null,
    val diffImage: String? = null,
    val id: String? = null,
)

/**
 * The last Compare with Baseline, changed previews first; [stopped]: it was stopped before the end. [kind]:
 * `previews`, or `screens` after a Screen Tour; [note]: the tour's status line (what was saved, left out, redirected).
 */
@Serializable
data class PreviewComparisons(val results: List<PreviewComparison>, val stopped: Boolean = false, val kind: String = "previews", val note: String? = null)

/** The routes a Screen Tour visits, and those it leaves out (they take parameters). */
@Serializable
data class TourPlan(val routes: List<String>, val skipped: List<String>)

@Serializable
data class OpenPreview(val preview: Preview? = null)

/** The long task running now (matrix, baseline, compare) and where it is; both absent when none runs. */
@Serializable
data class PreviewTask(val task: String? = null, val text: String? = null)

object PreviewProtocol {
    val list = Method("preview.list", EMPTY, Previews.serializer())

    /** Shows the preview whose call is at that line (one line either way); reloads once when it is not registered. */
    val showAt = Method("preview.showAt", PreviewAt.serializer(), PreviewShown.serializer())
    val show = Method("preview.show", PreviewId.serializer(), PreviewShown.serializer())

    /** Back to the app. */
    val close = Method("preview.close", EMPTY, EMPTY)
    val getOpen = Method("preview.getOpen", EMPTY, OpenPreview.serializer())
    val props = Method("preview.props", PreviewId.serializer(), PreviewProps.serializer())
    val setProps = Method("preview.setProps", SetPreviewProps.serializer(), Applied.serializer())

    /** Light, dark, largest text, narrow (320 pt) and landscape; the device is put back afterwards, also when stopped. */
    val matrix = Method("preview.matrix", PreviewId.serializer(), PreviewMatrix.serializer())

    /** One picture per preview in `.dockside/previews/<platform>/`, the status bar left out. */
    val saveBaseline = Method("preview.saveBaseline", PreviewIds.serializer(), BaselineSaved.serializer())
    val compare = Method("preview.compare", PreviewIds.serializer(), PreviewComparisons.serializer())

    /** The results of the last Compare with Baseline. */
    val results = Method("preview.results", EMPTY, PreviewComparisons.serializer())
    val getTask = Method("preview.getTask", EMPTY, PreviewTask.serializer())

    /** Stops the matrix or baseline running now. */
    val stop = Method("preview.stop", EMPTY, EMPTY)

    /** Screen Tour: every Expo Router route in light and dark mode, animations off; `preview.stop` stops it too. */
    val tourPlan = Method("tour.plan", EMPTY, TourPlan.serializer())

    /** The pictures kept in `.dockside/tour/<device>`; the routes that could not be captured are the results. */
    val tourSaveBaseline = Method("tour.saveBaseline", EMPTY, PreviewComparisons.serializer())
    val tourCompare = Method("tour.compare", EMPTY, PreviewComparisons.serializer())

    val all = listOf(list, showAt, show, close, getOpen, props, setProps, matrix, saveBaseline, compare, results, getTask, stop, tourPlan, tourSaveBaseline, tourCompare)

    /** A preview was shown on the device, or the device went back to the app (null). */
    val open = Event("preview/open", OpenPreview.serializer())

    /** A long task started, moved on, or ended (both fields absent). */
    val task = Event("preview/task", PreviewTask.serializer())

    val events = listOf(open, task)
}
