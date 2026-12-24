// Dockside for VS Code: finds the app, runs the daemon, and gives Dockside its views, commands and status bar
// (docs/vscode/foundations/extension-shell.md).
import * as vscode from 'vscode';
import { A11yControl } from './a11y/A11yControl';
import { DesignControl } from './design/DesignControl';
import { AnimationControl } from './animation/AnimationControl';
import { TimelineControl } from './timeline/TimelineControl';
import { CpuControl } from './perf/CpuControl';
import { RecordingControl } from './recording/RecordingControl';
import { TestingControl } from './testing/TestingControl';
import { PerfControl } from './perf/PerfControl';
import { StateControl } from './state/StateControl';
import { StorageControl } from './storage/StorageControl';
import { ReleaseControl } from './release/ReleaseControl';
import { BundleControl } from './bundle/BundleControl';
import { L10nControl } from './l10n/L10nControl';
import { EasControl } from './eas/EasControl';
import { HealthControl } from './health/HealthControl';
import { ArchControl } from './arch/ArchControl';
import { PushControl } from './push/PushControl';
import { McpControl } from './mcp/McpControl';
import type { PushPreset } from './protocol/generated';
import { AppToolsControl } from './apptools/AppToolsControl';
import { DaemonClient, settingsOf, type DaemonState } from './daemon/DaemonClient';
import { DebuggerControl } from './debugger/Debugger';
import { bindEditorRequests, createCodeModel } from './editor/handlers';
import { PreviewControl, previewImage } from './preview/PreviewControl';
import { FlavorPicker } from './flavors/Flavors';
import { detectApp, type DetectedApp } from './project/detect';
import { Runner } from './run/commands';
import type { Device, SourceLocation } from './protocol/generated';
import { setFigmaToken } from './settings/figma';
import { appRootProblem, settingsAction } from './settings/rules';
import { registerDeviceCommands } from './device/commands';
import { registerErrorChatCommands } from './chat/ErrorChatCommands';
import { NetworkControl } from './network/NetworkControl';
import { registerCrashCommands } from './crash/CrashCommands';
import { RouterControl } from './router/RouterControl';
import { DeviceSettingsControl } from './settings/DeviceSettingsControl';
import { InspectorControl } from './inspector/InspectorControl';
import { writeStyleToCode } from './style/writeToCode';
import { DeviceStatus } from './status';
import { DocksidePanel, VIEW_ID, type Blocker } from './views/DocksidePanel';
import type { OutputAppended, OutputKind } from './webview-messages';

let daemon: DaemonClient | undefined;

/** What the integration tests read. */
export interface DocksideApi {
  readonly app: DetectedApp | undefined;
  daemon(): DaemonClient | undefined;
  /** The panel's view: whether VS Code made its page, and whether it is in front (for the tests). */
  panel(): { open: boolean; visible: boolean };
  /** The MCP servers Dockside offers to VS Code chat (for the tests). */
  mcpServers(): Promise<vscode.McpServerDefinition[]>;
  /** The Styles tab's Write to Code. */
  writeStyle(location: SourceLocation, overrides: Record<string, unknown>): Promise<{ message: string; written: boolean }>;
}

export function activate(context: vscode.ExtensionContext): DocksideApi {
  const output = vscode.window.createOutputChannel('Dockside');
  const found = findApp();
  void vscode.commands.executeCommand('setContext', 'dockside.hasApp', !!found);
  const rootProblem = found ? undefined : configuredRootProblem();
  // The panel's view is listed where there is an app, or a setting that points at none (to say why).
  void vscode.commands.executeCommand('setContext', 'dockside.showPanel', !!found || !!rootProblem);
  if (rootProblem) {
    output.appendLine(rootProblem);
    void vscode.window.showWarningMessage(rootProblem, 'Open Settings').then((c) => c && openSettings('dockside.app.root'));
  }

  const daemonChanged = new vscode.EventEmitter<DaemonState>();
  const blockerChanged = new vscode.EventEmitter<void>();
  const blocker: Blocker = {
    reason: () =>
      !found ? rootProblem ?? 'No React Native app in this workspace.'
        : !vscode.workspace.isTrusted ? 'Dockside runs the project’s build and bundler: trust this folder to use it.'
          : undefined,
    onDidChange: blockerChanged.event,
  };
  let panel: DocksidePanel | undefined;
  let stateControl: StateControl | undefined;
  const status = new DeviceStatus();
  const runner = new Runner(() => daemon, (tab) => panel?.showTab(tab));
  const flavors = new FlavorPicker(context.workspaceState, () => daemon, found?.app.root);
  const debug = new DebuggerControl(() => daemon);
  panel = new DocksidePanel(context.extensionUri, () => daemon, blocker, daemonChanged.event, {
    'view.l10n': () => l10n.current(),
    'view.eas': () => eas.current(),
    // Answers once the shortcut is done, which the page's touches wait for.
    'view.editOnDevice': async (params) => { await vscode.commands.executeCommand('dockside.editOnDevice', (params as { key: string }).key); },
    'view.output': (params) => ({ text: runner.terminals.of((params as { kind: OutputKind }).kind).text() }),
    'view.copy': async (params) => {
      await vscode.env.clipboard.writeText(String((params as { text: string }).text));
      return {};
    },
    'view.warn': (params) => {
      void vscode.window.showWarningMessage(String((params as { message: string }).message));
      return {};
    },
    'view.following': () => ({ on: vscode.workspace.getConfiguration('dockside').get<boolean>('inspector.followEditorCursor', true) }),
    'view.toggleFollow': async () => {
      await vscode.commands.executeCommand('dockside.inspect.followEditorCursor.toggle');
      return {};
    },
    'view.stateFollowing': () => ({ on: stateControl?.isFollowing ?? true }),
    'view.image': (params) => previewImage(String((params as { path: string }).path)),
    'view.pushSend': async (params) => ({ status: await push.send(params as PushPreset) }),
    'view.pushConfirmDelete': async (params) => ({ ok: await push.confirmDelete(String((params as { name: string }).name)) }),
    'view.writeStyle': (params) => {
      const p = params as { location: SourceLocation; overrides: Record<string, unknown> };
      return writeStyleToCode(p.location, p.overrides);
    },
  });
  const forwardOutput = (kind: OutputKind) => runner.terminals.of(kind).onDidWrite((text) =>
    panel!.post({ type: 'event', event: 'view/output', payload: { kind, text } satisfies OutputAppended }));
  context.subscriptions.push(
    output, daemonChanged, blockerChanged, status, runner, flavors, debug, panel, forwardOutput('metro'), forwardOutput('build'), forwardOutput('nativeLog'),
    vscode.window.registerWebviewViewProvider(VIEW_ID, panel, DocksidePanel.registration),
  );

  const showTool = async (tab: string) => panel!.showTab(tab);
  const network = new NetworkControl(() => daemon, () => !!panel?.visible, (tab) => void showTool(tab));
  context.subscriptions.push(network);
  context.subscriptions.push(...registerCrashCommands(() => daemon, (tab) => void showTool(tab)));
  const router = new RouterControl(() => daemon, () => found?.app.root);
  const inspector = new InspectorControl(() => daemon);
  const previews = new PreviewControl(() => daemon, (tab) => void showTool(tab), () => panel!.post({ type: 'event', event: 'view/previewsChanged', payload: {} }));
  const a11y = new A11yControl(() => daemon, (tab) => void showTool(tab));
  const design = new DesignControl(() => daemon, context.secrets, (tab) => void showTool(tab), (text) => panel!.post({ type: 'event', event: 'view/designStatus', payload: { text } }));
  const animations = new AnimationControl(() => daemon, (tab) => void showTool(tab));
  const timeline = new TimelineControl(() => daemon, (tab) => void showTool(tab), (action) => panel!.post({ type: 'event', event: 'view/timeline', payload: { action } }));
  const cpu = new CpuControl(() => daemon, (tab) => void showTool(tab));
  const perf = new PerfControl(() => daemon, (tab) => void showTool(tab));
  stateControl = new StateControl(() => daemon, (tab) => void showTool(tab), (action, on) => panel!.post({ type: 'event', event: 'view/state', payload: { action, on } }));
  const storage = new StorageControl(() => daemon, (tab) => void showTool(tab), (action) => panel!.post({ type: 'event', event: 'view/storage', payload: { action } }));
  const code = createCodeModel();
  const recording = new RecordingControl(() => daemon);
  const testing = new TestingControl(() => daemon);
  const release = new ReleaseControl(() => daemon, (tab) => void showTool(tab), (state) => panel!.post({ type: 'event', event: 'view/release', payload: state }));
  const bundle = new BundleControl(() => daemon, (tab) => void showTool(tab), (state) => panel!.post({ type: 'event', event: 'view/bundle', payload: state }));
  const l10n = new L10nControl(() => daemon, (tab) => void showTool(tab), (state) => panel!.post({ type: 'event', event: 'view/l10n', payload: state }));
  const eas = new EasControl(() => daemon, (tab) => void showTool(tab), (state) => panel!.post({ type: 'event', event: 'view/eas', payload: state }), () => found?.app.root);
  const health = new HealthControl(() => daemon, (tab) => void showTool(tab), () => found?.app.root);
  const arch = new ArchControl(() => daemon, (tab) => void showTool(tab), () => panel!.post({ type: 'event', event: 'view/archRefresh', payload: {} }));
  const push = new PushControl(() => daemon, (tab) => void showTool(tab), (text) => panel!.post({ type: 'event', event: 'view/pushStatus', payload: { text } }));
  const mcp = new McpControl(() => daemon, daemonChanged.event, () => found?.app.root);
  const appTools = new AppToolsControl(() => daemon, (tab) => void showTool(tab), (action) => panel!.post({ type: 'event', event: 'view/appTools', payload: action }));
  context.subscriptions.push(router, new DeviceSettingsControl(() => daemon), inspector, previews, a11y, design, animations, timeline, cpu, perf, stateControl, storage, appTools, recording, testing, release, bundle, l10n, eas, health, arch, push, mcp, { dispose: () => code.dispose() });

  context.subscriptions.push(
    vscode.commands.registerCommand('dockside.selectDevice', () => selectDevice()),
    vscode.commands.registerCommand('dockside.shutdownDevice', () => daemon?.connection.request('device.shutdown', {})),
    vscode.commands.registerCommand('dockside.showDevice', () => panel!.show()),
    vscode.commands.registerCommand('dockside.showTool', (tab: string) => showTool(tab)),
    vscode.commands.registerCommand('dockside.showLogs', () => showTool('Logs')),
    vscode.commands.registerCommand('dockside.showNativeLogs', () => showTool('Native Logs')),
    vscode.commands.registerCommand('dockside.clearLogs', async () => {
      if (daemon?.state.kind === 'running') await daemon.state.connection.request('log.clear', {});
    }),
    vscode.commands.registerCommand('dockside.openSource', (file: string, line: number, column?: number) => openSource(file, line, column)),
    vscode.commands.registerCommand('dockside.restartDaemon', () => daemon?.restart()),
    vscode.commands.registerCommand('dockside.showDaemonLog', () => output.show(true)),
    vscode.commands.registerCommand('dockside.openSettings', () => openSettings()),
    vscode.commands.registerCommand('dockside.design.setFigmaToken', () => setFigmaToken(context.secrets)),
    registerDeviceCommands(() => daemon),
    ...registerErrorChatCommands(() => daemon, () => found?.app.root),
  );

  const start = () => {
    if (!found || daemon || !vscode.workspace.isTrusted) return;
    daemon = new DaemonClient(context, found.folder, output, (connection) =>
      vscode.Disposable.from(
        bindEditorRequests(connection, context.secrets, showTool, code),
        previews.bind(connection),
        a11y.bind(connection),
        l10n.bind(connection),
        health.bind(connection),
        arch.bind(connection),
        animations.bind(connection),
        timeline.bind(connection),
        perf.bind(connection),
        recording.bind(connection),
        testing.bind(connection),
        connection.on('device/selected', ({ device }) => status.update({ selected: device })),
        connection.on('device/session', ({ session }) => status.update({ session })),
        connection.on('device/activity', ({ text }) => status.update({ activity: text })),
        connection.on('device/mirror', ({ session }) => status.update({ mirror: session })),
        runner.bind(connection),
        flavors.bind(connection),
        debug.bind(connection),
        network.bind(connection),
        router.bind(connection),
        inspector.bind(connection),
      ),
    );
    context.subscriptions.push(
      daemon,
      daemon.onDidChangeState(async (state) => {
        status.daemonChanged(state);
        runner.daemonChanged(state.kind === 'running');
        flavors.daemonChanged(state.kind === 'running');
        debug.daemonChanged(state.kind === 'running');
        network.daemonChanged(state.kind === 'running');
        router.daemonChanged(state.kind === 'running');
        inspector.daemonChanged(state.kind === 'running');
        a11y.daemonChanged(state.kind === 'running');
        timeline.daemonChanged(state.kind === 'running');
        perf.daemonChanged(state.kind === 'running');
        recording.daemonChanged(state.kind === 'running');
        testing.daemonChanged(state.kind === 'running');
        daemonChanged.fire(state);
        if (state.kind === 'running') status.update(await state.connection.request('device.getState', {}).catch(() => ({})));
      }),
    );
    void daemon.start();
  };

  context.subscriptions.push(
    vscode.workspace.onDidGrantWorkspaceTrust(() => {
      blockerChanged.fire();
      start();
    }),
    vscode.workspace.onDidChangeConfiguration(async (e) => {
      const folder = found?.folder ?? vscode.workspace.workspaceFolders?.[0];
      const action = settingsAction((section) => e.affectsConfiguration(section, folder));
      if (action === 'reload') {
        const choice = await vscode.window.showInformationMessage('Reload the window for Dockside to find the app in its new folder?', 'Reload Window');
        if (choice === 'Reload Window') await vscode.commands.executeCommand('workbench.action.reloadWindow');
      } else if (action === 'restart' && daemon) {
        const choice = await vscode.window.showInformationMessage('Restart Dockside to use the new settings?', 'Restart');
        if (choice === 'Restart') await daemon.restart();
      } else if (action === 'update' && daemon?.state.kind === 'running') {
        // The daemon reads them at the next Run (port, build, environment) or app start (debugger).
        const settings = settingsOf(vscode.workspace.getConfiguration('dockside', found!.folder));
        await daemon.state.connection.request('settings.update', { settings }).catch((err: Error) => output.appendLine(`The settings did not reach the daemon: ${err.message}`));
      }
    }),
  );
  if (found) output.appendLine(`React Native app: ${found.app.root} (${found.app.kind}, react-native ${found.app.reactNativeVersion})`);
  start();
  // Like the JetBrains tool window, the panel is in front the first time; after that VS Code keeps the side bar as
  // the developer left it.
  if (found && !context.workspaceState.get<boolean>('dockside.panelShown')) {
    void context.workspaceState.update('dockside.panelShown', true);
    setTimeout(() => { if (!panel!.isOpen) panel!.show(true); }, 0);
  }
  return { app: found?.app, daemon: () => daemon, panel: () => ({ open: !!panel?.isOpen, visible: !!panel?.visible }), mcpServers: () => mcp.definitions(), writeStyle: writeStyleToCode };
}

export async function deactivate(): Promise<void> {
  await daemon?.stop();
  daemon = undefined;
}

/** Dockside's settings in the Settings editor, or one of them. */
function openSettings(key?: string): Thenable<unknown> {
  return vscode.commands.executeCommand('workbench.action.openSettings', key ?? '@ext:sbaiahmed1.dockside-rn');
}

/** Why no app was found, when a folder names one in `dockside.app.root` that is not a React Native app. */
function configuredRootProblem(): string | undefined {
  for (const folder of vscode.workspace.workspaceFolders ?? []) {
    const configured = vscode.workspace.getConfiguration('dockside', folder).get<string>('app.root', '');
    const problem = appRootProblem(configured, !!detectApp(folder.uri.fsPath, configured));
    if (problem) return problem;
  }
  return undefined;
}

/** The first workspace folder with a React Native app. */
function findApp(): { folder: vscode.WorkspaceFolder; app: DetectedApp } | undefined {
  for (const folder of vscode.workspace.workspaceFolders ?? []) {
    if (folder.uri.scheme !== 'file') continue;
    const app = detectApp(folder.uri.fsPath, vscode.workspace.getConfiguration('dockside', folder).get<string>('app.root', ''));
    if (app) return { folder, app };
  }
  return undefined;
}

/**
 * Opens [file] at [line] (1-based, as Metro reports it) and [column] (0-based) in the active editor group: the panel
 * is in the side bar, so no editor covers it.
 */
async function openSource(file: string, line: number, column = 0): Promise<void> {
  const position = new vscode.Position(Math.max(0, line - 1), Math.max(0, column));
  await vscode.window.showTextDocument(vscode.Uri.file(file), {
    selection: new vscode.Range(position, position),
    viewColumn: vscode.ViewColumn.Active,
    preview: true,
  });
}

async function selectDevice(): Promise<void> {
  if (!daemon || daemon.state.kind !== 'running') {
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return;
  }
  const connection = daemon.connection;
  type Item = vscode.QuickPickItem & { device?: Device };
  const pick = vscode.window.createQuickPick<Item>();
  pick.placeholder = 'Choose a simulator, emulator or phone';
  pick.busy = true;
  const show = (devices: Device[], problems: string[]) => {
    const byPlatform = (platform: Device['platform'], label: string): Item[] => {
      const list = devices.filter((d) => d.platform === platform);
      return list.length
        ? [{ label, kind: vscode.QuickPickItemKind.Separator }, ...list.map((d) => ({
          label: `$(${d.running ? 'circle-filled' : 'circle-outline'}) ${d.name}`,
          description: d.osVersion,
          detail: d.running ? undefined : 'Boots when chosen',
          device: d,
        }))]
        : [];
    };
    pick.items = [
      ...byPlatform('ios', 'iOS'),
      ...byPlatform('android', 'Android'),
      ...problems.map((p) => ({ label: `$(warning) ${p}`, alwaysShow: true })),
    ];
  };
  const initial = await connection.request('device.list', {}).catch(() => ({ devices: [], problems: [] }));
  show(initial.devices, initial.problems);
  pick.show();
  const refreshed = connection.request('device.refresh', {}).then((l) => show(l.devices, l.problems)).catch(() => undefined);
  void refreshed.finally(() => (pick.busy = false));
  const chosen = await new Promise<Device | undefined>((resolve) => {
    pick.onDidAccept(() => resolve(pick.selectedItems[0]?.device));
    pick.onDidHide(() => resolve(undefined));
  });
  pick.dispose();
  if (chosen) await connection.request('device.select', { id: chosen.id });
}
