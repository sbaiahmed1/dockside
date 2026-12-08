package dev.dockside.core.host

/** How much a notice matters. */
enum class NoticeLevel { INFO, WARNING, ERROR }

/** A button on a notice; the notice goes once it is used. */
class NoticeAction(val label: String, val run: () -> Unit)

/** Tells the user something outside Dockside's views (an IDE balloon, a VS Code message). */
interface Notifier {
    fun notify(title: String, text: String, level: NoticeLevel, actions: List<NoticeAction> = emptyList())
}

/** Asks the host's UI to show something (a tab of the device window). */
interface UiRequests {
    /** Shows the tab titled [title] ("Crashes", "Health"). */
    fun showTab(title: String)
}

/** Where to find Node: the interpreter the user configured in the IDE, if any. */
interface NodeLocator {
    fun configuredNode(): String?
}

/** Logs notices: for hosts with no UI (tests, a command line). */
object LogNotifier : Notifier {
    override fun notify(title: String, text: String, level: NoticeLevel, actions: List<NoticeAction>) {
        val log = docksideLogger<LogNotifier>()
        when (level) {
            NoticeLevel.INFO -> log.info("$title: $text")
            NoticeLevel.WARNING -> log.warn("$title: $text")
            NoticeLevel.ERROR -> log.warn("$title: $text")
        }
    }
}

object NoUi : UiRequests {
    override fun showTab(title: String) {}
}

object PathNode : NodeLocator {
    override fun configuredNode(): String? = null
}
