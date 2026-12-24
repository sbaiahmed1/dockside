package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method

/**
 * Every request and event of the protocol, in one place: the TypeScript types are generated from it, and a test
 * checks the names and that the daemon answers every method. Each feature adds its domain's declarations here.
 */
object Registry {
    val methods: List<Method<*, *>> = listOf(
        DaemonMethods.hello, DaemonMethods.shutdown,
        EventsProtocol.subscribe, EventsProtocol.unsubscribe,
        DeviceProtocol.list, DeviceProtocol.refresh, DeviceProtocol.getState, DeviceProtocol.select, DeviceProtocol.shutdown,
        DeviceProtocol.touch, DeviceProtocol.key, DeviceProtocol.button, DeviceProtocol.rotate, DeviceProtocol.fold, DeviceProtocol.setViewport, DeviceProtocol.setPanelVisible,
        DeviceProtocol.startMirror, DeviceProtocol.stopMirror,
        LogProtocol.get, LogProtocol.clear,
        RunProtocol.getState, RunProtocol.start, RunProtocol.stop, RunProtocol.reload, RunProtocol.openDevMenu,
        RunProtocol.relaunch, RunProtocol.closePreview,
        FlavorProtocol.list, FlavorProtocol.select,
        DaemonMethods.updateSettings, DaemonMethods.getSettings,
        NetworkProtocol.list, NetworkProtocol.details, NetworkProtocol.body, NetworkProtocol.clear, NetworkProtocol.getLab,
        NetworkProtocol.setProfile, NetworkProtocol.setLoss, NetworkProtocol.setRules, NetworkProtocol.release,
        NetworkProtocol.draft, NetworkProtocol.curl, NetworkProtocol.resend,
        CrashProtocol.list, CrashProtocol.report,
        RouterProtocol.state, RouterProtocol.open, RouterProtocol.back, RouterProtocol.refreshRoutes,
        *DeviceSettingsProtocol.all.toTypedArray(),
        *InspectorProtocol.all.toTypedArray(),
        *ComponentsProtocol.all.toTypedArray(),
        *StyleProtocol.all.toTypedArray(),
        *LayoutProtocol.all.toTypedArray(),
        *PreviewProtocol.all.toTypedArray(),
        *A11yProtocol.all.toTypedArray(),
        *DesignProtocol.all.toTypedArray(),
        *AnimationProtocol.all.toTypedArray(),
        *TimelineProtocol.all.toTypedArray(),
        *CpuProtocol.all.toTypedArray(),
        *PerfProtocol.all.toTypedArray(),
        *StateProtocol.all.toTypedArray(),
        *StorageProtocol.all.toTypedArray(),
        *AppToolsProtocol.all.toTypedArray(),
        *RecordingProtocol.all.toTypedArray(),
        *TestingProtocol.all.toTypedArray(),
        *ReleaseProtocol.all.toTypedArray(),
        *AppSizeProtocol.all.toTypedArray(),
        *BundleProtocol.all.toTypedArray(),
        *L10nProtocol.all.toTypedArray(),
        *EasProtocol.all.toTypedArray(),
        *HealthProtocol.all.toTypedArray(),
        *ArchProtocol.all.toTypedArray(),
        *PushProtocol.all.toTypedArray(),
        *McpProtocol.all.toTypedArray(),
        *MemoryProtocol.all.toTypedArray(),
        *StartupProtocol.all.toTypedArray(),
        *RendersProtocol.all.toTypedArray(),
        DebuggerProtocol.attach, DebuggerProtocol.detach, DebuggerProtocol.sessionEnded, DebuggerProtocol.getState, DebuggerProtocol.status,
    )

    /** Requests the daemon sends and the extension answers. */
    val reverse: List<Method<*, *>> = listOf(
        EditorProtocol.unsavedDocuments, EditorProtocol.applyEdits, EditorProtocol.previewCallCount, EditorProtocol.declaredProps,
        EditorProtocol.spreadsProps, EditorProtocol.openLocation, EditorProtocol.showTab, EditorProtocol.notify,
        EditorProtocol.secret, EditorProtocol.storeSecret, EditorProtocol.readClipboard, EditorProtocol.writeClipboard,
        DebuggerProtocol.startDebugging, DebuggerProtocol.stopDebugging,
    )

    val events: List<Event<*>> = listOf(
        DeviceProtocol.listChanged, DeviceProtocol.selected, DeviceProtocol.session, DeviceProtocol.activity, DeviceProtocol.mirror,
        LogProtocol.entries, LogProtocol.cleared, LogProtocol.nativeNote,
        RunProtocol.state, RunProtocol.buildNote, RunProtocol.metroState, RunProtocol.processStarted,
        RunProtocol.processOutput, RunProtocol.processExited,
        FlavorProtocol.changed,
        DebuggerProtocol.state,
        NetworkProtocol.requests, NetworkProtocol.cleared, NetworkProtocol.lab,
        CrashProtocol.changed,
        RouterProtocol.changed,
        *InspectorProtocol.events.toTypedArray(),
        *ComponentsProtocol.events.toTypedArray(),
        *StyleProtocol.events.toTypedArray(),
        *LayoutProtocol.events.toTypedArray(),
        *PreviewProtocol.events.toTypedArray(),
        *A11yProtocol.events.toTypedArray(),
        *DesignProtocol.events.toTypedArray(),
        *AnimationProtocol.events.toTypedArray(),
        *TimelineProtocol.events.toTypedArray(),
        *CpuProtocol.events.toTypedArray(),
        *RecordingProtocol.events.toTypedArray(),
        *TestingProtocol.events.toTypedArray(),
        *ReleaseProtocol.events.toTypedArray(),
        *AppSizeProtocol.events.toTypedArray(),
        *BundleProtocol.events.toTypedArray(),
        *EasProtocol.events.toTypedArray(),
        *HealthProtocol.events.toTypedArray(),
        *ArchProtocol.events.toTypedArray(),
        *PushProtocol.events.toTypedArray(),
        *McpProtocol.events.toTypedArray(),
        *PerfProtocol.events.toTypedArray(),
        *MemoryProtocol.events.toTypedArray(),
        *StartupProtocol.events.toTypedArray(),
        *RendersProtocol.events.toTypedArray(),
    )
}
