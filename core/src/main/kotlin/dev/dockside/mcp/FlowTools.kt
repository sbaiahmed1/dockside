package dev.dockside.mcp

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import dev.dockside.mcp.DocksideTools.bool
import dev.dockside.mcp.DocksideTools.str
import dev.dockside.mcp.DocksideTools.tool
import dev.dockside.testing.Flow
import dev.dockside.testing.FlowPlayer
import dev.dockside.testing.FlowRecorder
import dev.dockside.testing.FlowYaml
import dev.dockside.testing.FlowRecorder.Step
import java.io.File
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.sync.withLock

/** Maestro flows for agents: a step is kept once it worked on the device, so what is saved has passed. */
object FlowTools {
    private const val COMMANDS = "launchApp, tapOn, longPressOn, inputText, eraseText, pressKey, swipe, back, assertVisible, assertNotVisible, extendedWaitUntil, waitForAnimationToEnd, openLink"
    private const val REQUESTS = "Also assertRequest: {url: \"/login\", method: POST, status: 2xx, body: \"text\"} and assertNoRequest, for what the app sent since the last step that did something (assertNoRequest not right after launchApp, whose requests are not seen); Maestro skips these two"

    val all: List<DocksideTool> get() = listOf(
        tool("rn_flow_record", "Records a UI test as a Maestro flow in the project's .maestro folder, which also runs in CI. start begins; step plays Maestro steps on the device and keeps those that pass; undo drops the last one; save writes the flow; cancel drops it. " +
            "Begin with launchApp, so that it does not depend on where the app is, and check what the test is for with assertVisible. Ask the user first when a step writes to a real server, such as a payment: it does so now and each time the flow plays.",
            str("action", "start, step, undo, save or cancel"),
            str("steps", "With step: Maestro YAML, one or more, such as \"- tapOn: \\\"Save\\\"\" or \"- tapOn:\\n    id: \\\"save\\\"\". text and id are whole, or regular expressions; a point is \"50%,25%\". Commands: $COMMANDS. For a secret, inputText: \"\${NAME}\". $REQUESTS", ""),
            str("name", "With save: the flow's name", ""),
            bool("overwrite", "With save: replace a flow that has this name", false)) { ctx, args -> FlowRecorder.getInstance(ctx).drafting.withLock { record(ctx, args) } },

        tool("rn_flow_run", "Plays a Maestro flow of the project (.maestro) on the device and says which step failed and why. Without name, lists the flows. Ask the user first when it writes to a real server, such as a payment.",
            str("name", "The flow's file name; empty to list them", "")) { ctx, args -> run(ctx, args.string("name").trim()) },
    )

    private suspend fun record(ctx: DocksideContext, args: ToolArgs): String {
        val recorder = FlowRecorder.getInstance(ctx)
        fun draft() = recorder.draft ?: throw ToolError("No flow is being recorded: call with action start first.")
        return when (val action = args.string("action").trim().lowercase()) {
            "start" -> {
                DocksideTools.requireInput(ctx)
                val dropped = recorder.draft?.size ?: 0
                recorder.draft = emptyList()
                recorder.countFromDraft()
                "Recording." + if (dropped > 0) " The one before, with ${steps(dropped)}, was not saved and is gone." else ""
            }
            "step" -> { draft(); step(ctx, recorder, args.string("steps")) }
            "undo" -> {
                val steps = draft()
                val last = steps.lastOrNull() ?: throw ToolError("There is no step to drop.")
                recorder.draft = steps.dropLast(1)
                recorder.countFromDraft()
                "Dropped ${FlowYaml.line(last)}. ${steps(steps.size - 1)} left. The app stays as it is now."
            }
            "save" -> save(recorder, args.string("name").trim(), draft(), args.boolean("overwrite"))
            "cancel" -> { val steps = draft(); recorder.draft = null; "Dropped the recording, with ${steps(steps.size)}." }
            else -> throw ToolError("Unknown action $action: use start, step, undo, save or cancel.")
        }
    }

    private suspend fun step(ctx: DocksideContext, recorder: FlowRecorder, yaml: String): String {
        // A secret as rn_type_text takes it, under the name Maestro can be given it by.
        val steps = FlowYaml.read(FlowYaml.withVariables(yaml.trim())).steps
        if (steps.isEmpty()) throw ToolError("Give steps: Maestro YAML such as - tapOn: \"Save\".")
        steps.filterIsInstance<Step.Unsupported>().firstOrNull()?.let {
            throw ToolError("Cannot read \"${it.text}\" (line ${it.line}), so nothing was played. Steps are Maestro YAML, one \"- command\" a line. Commands: $COMMANDS. Points are percentages: \"50%,25%\".")
        }
        DocksideTools.requireInput(ctx)
        val player = FlowPlayer(ctx)
        val lines = mutableListOf<String>()
        for ((i, step) in steps.withIndex()) {
            val note = try {
                player.play(step, strict = true)
            } catch (e: FlowPlayer.Failed) {
                recorder.countFromDraft()
                val left = steps.size - i - 1
                lines += "Failed, not kept: ${FlowYaml.line(step)}: ${e.message}" + if (left > 0) " ${steps(left).replaceFirstChar(Char::uppercase)} after it did not run." else ""
                lines += "The flow has ${steps(recorder.draft.orEmpty().size)}."
                throw WaitTools.NotMet(lines.joinToString("\n"))
            }
            recorder.draft = recorder.draft.orEmpty() + step
            recorder.draftActs += recorder.lastAct
            lines += "${recorder.draft.orEmpty().size}. ${FlowYaml.line(step)}: ok" + note?.let { " ($it)" }.orEmpty()
        }
        return lines.joinToString("\n")
    }

    private fun save(recorder: FlowRecorder, name: String, steps: List<Step>, overwrite: Boolean): String {
        if (name.isEmpty()) throw ToolError("Give the flow a name.")
        if (steps.isEmpty()) throw ToolError("No step was kept, so there is nothing to save.")
        val file = recorder.file(name) ?: throw ToolError("No project is open.")
        try {
            recorder.save(name, steps, overwrite)
        } catch (e: FileAlreadyExistsException) {
            throw ToolError("${file.name} exists already. Choose another name, or give overwrite to replace it.")
        }
        recorder.draft = null
        return "Saved ${file.path} with ${steps(steps.size)}. Play it from the start with rn_flow_run, name ${file.name}." +
            Flow(null, steps).warning?.let { "\nWarning: $it" }.orEmpty()
    }

    private suspend fun run(ctx: DocksideContext, name: String): String {
        val recorder = FlowRecorder.getInstance(ctx)
        val files = recorder.files()
        if (name.isEmpty()) return if (files.isEmpty()) "No flows yet in ${recorder.flowsDir() ?: "the project"}. Record one with rn_flow_record."
            else files.joinToString("\n", "Flows in ${recorder.flowsDir()}:\n") { it.name + "\t" + about(it) }
        val file = files.firstOrNull { it.name == name } ?: files.firstOrNull { it.nameWithoutExtension == name }
            ?: throw ToolError("No flow $name in ${recorder.flowsDir() ?: "the project"}." + if (files.isEmpty()) "" else " There are: ${files.joinToString { it.name }}.")
        val flow = FlowYaml.read(file.readText())
        if (flow.steps.isEmpty()) throw ToolError("${file.name} has no steps.")
        DocksideTools.requireInput(ctx)
        val result = recorder.run(flow)
        if (!result.passed) throw WaitTools.NotMet("${file.name} failed.\n" + result.log.joinToString("\n"))
        return "${file.name} passed.\n" + result.log.joinToString("\n") + flow.warning?.let { "\nWarning: $it" }.orEmpty()
    }

    private fun about(file: File): String {
        val flow = FlowYaml.read(file.readText())
        return steps(flow.steps.size) + if (flow.unsupported.isEmpty()) "" else ", which Dockside cannot play: line ${flow.unsupported.joinToString { "${it.line}" }}"
    }

    private fun steps(n: Int) = if (n == 1) "1 step" else "$n steps"
}
