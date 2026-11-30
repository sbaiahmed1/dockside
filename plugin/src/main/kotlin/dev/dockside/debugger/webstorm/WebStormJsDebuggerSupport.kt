package dev.dockside.debugger.webstorm

import com.google.common.collect.HashBiMap
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.ui.RunContentManager
import com.intellij.javascript.debugger.LocalFileSystemFileFinder
import com.intellij.javascript.debugger.RemoteDebuggingFileFinder
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.Urls
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.jetbrains.debugger.wip.BootstrapProvider
import com.jetbrains.debugger.wip.BrowserChromeDebugProcess
import com.jetbrains.debugger.wip.WipRemoteVmConnection
import dev.dockside.debugger.AttachedDebugger
import dev.dockside.debugger.JsDebuggerSupport
import java.net.InetSocketAddress

/**
 * Starts WebStorm's Chrome-protocol debugger against Dockside's DevTools proxy, the same way the
 * IDE attaches to remote Chrome targets. Source maps served by Metro map bundle locations to files.
 */
class WebStormJsDebuggerSupport : JsDebuggerSupport {
    private companion object {
        const val SESSION_PREFIX = "React Native: "
    }

    override fun attach(project: Project, port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger {
        val url = Urls.newFromEncoded(pageUrl)
        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                val vmConnection = WipRemoteVmConnection(url, null, BootstrapProvider(session.project))
                // Metro's source maps (requested with absolute source paths) point at files on disk.
                // RemoteDebuggingFileFinder only consults its URL mappings in findFile and asks its
                // parent when guessing, so without a local parent a pause is shown in the bundle.
                val fileFinder = RemoteDebuggingFileFinder(HashBiMap.create<String, VirtualFile>(), LocalFileSystemFileFinder())
                val process = BrowserChromeDebugProcess(session, fileFinder, vmConnection, null).apply {
                    scriptsCanBeReloaded = true
                    elementsInspectorEnabled = false
                }
                // The session may start the process asynchronously, so connect from here.
                vmConnection.open(InetSocketAddress("127.0.0.1", port))
                return process
            }
        }
        // Re-attaching after an app restart replaces earlier, finished tabs instead of piling them up.
        val contents = RunContentManager.getInstance(project)
        val executor = DefaultDebugExecutor.getDebugExecutorInstance()
        contents.allDescriptors
            .filter { it.displayName?.startsWith(SESSION_PREFIX) == true && it.processHandler?.isProcessTerminated != false }
            .forEach { contents.removeRunContent(executor, it) }
        val session = XDebuggerManager.getInstance(project).newSessionBuilder(starter)
            .sessionName("$SESSION_PREFIX$title")
            .showTab(true)
            .showToolWindowOnSuspendOnly(true)
            .startSession()
            .session
        session.addSessionListener(object : com.intellij.xdebugger.XDebugSessionListener {
            override fun sessionStopped() = onStopped()
        })
        return object : AttachedDebugger {
            override val isActive: Boolean get() = !session.isStopped
            override fun stop() = session.stop()
        }
    }
}
