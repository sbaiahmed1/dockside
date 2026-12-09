package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/**
 * One accessibility issue of the last audit. [severity]: error, warning or info; [reference]: the EN 301 549 / WCAG
 * clause, short, and [standard] its description; [screen]: the route it was found on (Audit Every Screen);
 * [file]/[line] (1-based): a configuration file it comes from; [isNew]: not in the baseline.
 */
@Serializable
data class A11yIssueItem(
    val index: Int,
    val rule: String,
    val severity: String,
    val title: String,
    val message: String,
    val component: String,
    val element: String,
    val reference: String,
    val standard: String,
    val frame: Rect? = null,
    val screen: String? = null,
    val file: String? = null,
    val line: Int? = null,
    val isNew: Boolean = false,
)

/** A stop of the screen reader's focus order and what it announces. */
@Serializable
data class A11yFocusStop(val index: Int, val order: Int, val announcement: String, val component: String, val element: String, val frame: Rect? = null)

/** An element the platform exposes to VoiceOver / TalkBack, or a React stop it does not ([status]). */
@Serializable
data class A11yNativeRow(val role: String, val text: String, val status: String, val frame: Rect? = null)

/** A screen of Audit Every Screen; [note]: why it was not audited. */
@Serializable
data class A11yScreen(val screen: String, val audited: Boolean, val issues: Int = 0, val note: String? = null)

/** The last result compared with the baseline saved at [savedAt]. */
@Serializable
data class A11yComparison(val savedAt: String, val new: Int, val fixed: Int, val open: Int)

/**
 * The last audit. [native]: the platform's tree (absent when it could not be read); [screenReader]: VoiceOver or
 * TalkBack; [full]: the full audit (conditions, motion) ran.
 */
@Serializable
data class A11yResult(
    val issues: List<A11yIssueItem>,
    val focus: List<A11yFocusStop>,
    val native: List<A11yNativeRow>? = null,
    val nativeOnly: Int = 0,
    val checked: Int,
    val platform: String,
    val screenReader: String,
    val full: Boolean,
    val screenName: String? = null,
    val screens: List<A11yScreen> = emptyList(),
    val comparison: A11yComparison? = null,
)

/** The last audit, absent before one ran (or once the app went away). */
@Serializable
data class A11yState(val result: A11yResult? = null, val outlined: Boolean = false, val hasBaseline: Boolean = false)

/**
 * Runs an audit: [scope] screen (the screen the app shows), full (also moving content and the screen at the
 * largest text, dark, Increase Contrast, landscape…; [steps] limits those) or all (every route).
 */
@Serializable
data class A11yAudit(val scope: String = "screen", val steps: List<String>? = null)

/** [message]: why nothing was audited. */
@Serializable
data class A11yAudited(val result: A11yResult? = null, val stopped: Boolean = false, val message: String? = null)

/** An issue ([issue]) or a focus stop ([stop]) of the last result, by index; [native] a row of the native tree. */
@Serializable
data class A11yTarget(val issue: Int? = null, val stop: Int? = null, val native: Int? = null)

/** [message]: why the code could not be opened. */
@Serializable
data class A11yOpened(val opened: Boolean, val message: String? = null)

@Serializable
data class A11yOutlined(val on: Boolean)

@Serializable
data class A11yBaselineSaved(val path: String? = null)

/** [format]: html, json or xml (JUnit); from the file's extension when absent. */
@Serializable
data class A11yExport(val path: String, val format: String? = null)

@Serializable
data class A11yExported(val path: String, val format: String)

/** An issue of the last audit at a line (1-based) of the project's code, for the editor's diagnostics. */
@Serializable
data class A11yLocation(
    val file: String,
    val line: Int,
    val index: Int,
    val rule: String,
    val severity: String,
    val title: String,
    val message: String,
    val reference: String,
)

@Serializable
data class A11yLocations(val locations: List<A11yLocation>)

/** Every issue's frame and severity, drawn on the device while [on]. */
@Serializable
data class A11yOutline(val on: Boolean, val boxes: List<A11yBox> = emptyList())

@Serializable
data class A11yBox(val rect: Rect, val severity: String)

/** The audit running now and where it is; both absent when none runs. */
@Serializable
data class A11yTask(val task: String? = null, val text: String? = null)

/** The EN 301 549 / WCAG reference of each rule, for the editor's own checks. */
@Serializable
data class A11yReference(val rule: String, val short: String, val description: String)

@Serializable
data class A11yReferences(val references: List<A11yReference>)

@Serializable
data class A11yRules(val rules: List<String>)

object A11yProtocol {
    val get = Method("a11y.get", EMPTY, A11yState.serializer())

    /** One audit runs at a time; a full audit puts the device's settings back afterwards, also when cancelled. */
    val audit = Method("a11y.audit", A11yAudit.serializer(), A11yAudited.serializer())
    val cancel = Method("a11y.cancel", EMPTY, EMPTY)
    val getTask = Method("a11y.getTask", EMPTY, A11yTask.serializer())

    /** Outlines it on the device for 4 s (`inspector/highlight`), opening its screen first when it was found on another. */
    val show = Method("a11y.show", A11yTarget.serializer(), EMPTY)

    /** Opens the code that creates the issue's or the stop's element. */
    val open = Method("a11y.open", A11yTarget.serializer(), A11yOpened.serializer())
    val setOutlined = Method("a11y.setOutlined", A11yOutlined.serializer(), EMPTY)

    /** Saves the last result in `.dockside/accessibility-baseline.json`. */
    val saveBaseline = Method("a11y.saveBaseline", EMPTY, A11yBaselineSaved.serializer())

    /** The EN 301 549 conformance report (HTML), or JSON / JUnit XML for CI. */
    val export = Method("a11y.export", A11yExport.serializer(), A11yExported.serializer())
    val locations = Method("a11y.locations", EMPTY, A11yLocations.serializer())
    val references = Method("a11y.references", A11yRules.serializer(), A11yReferences.serializer())

    val all = listOf(get, audit, cancel, getTask, show, open, setOutlined, saveBaseline, export, locations, references)

    /** A new result (or none), the baseline comparison, or the outline switch changed. */
    val result = Event("a11y/result", A11yState.serializer())
    val locationsChanged = Event("a11y/locations", A11yLocations.serializer())
    val outline = Event("a11y/outline", A11yOutline.serializer())
    val task = Event("a11y/task", A11yTask.serializer())

    val events = listOf(result, locationsChanged, outline, task)
}
