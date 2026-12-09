// Run App, Rebuild and Run, Stop, Reload, Dev Menu, Back to App, and the run's terminals and status
// (docs/vscode/run-debug/run.md).
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';
import type { ProcessKind, RunStatus } from '../protocol/generated';
import { ProcessTerminals } from './ProcessTerminals';
import { RunStatusItem } from './RunStatusItem';

export class Runner implements vscode.Disposable {
  readonly terminals = new ProcessTerminals();
  readonly status = new RunStatusItem();
  private readonly commands: vscode.Disposable[];
  private lastState: RunStatus['state'] = 'idle';

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    /** Shows a tab of the Dockside panel ("Metro", "Build"). */
    private readonly showTab: (tab: string) => void,
  ) {
    const r = vscode.commands.registerCommand;
    this.commands = [
      r('dockside.run', () => this.start(false)),
      r('dockside.rebuildAndRun', () => this.start(true)),
      r('dockside.stop', () => this.connection()?.request('run.stop', {})),
      r('dockside.reload', () => this.deliver('run.reload', 'reload')),
      r('dockside.openDevMenu', () => this.deliver('run.openDevMenu', 'open the dev menu')),
      r('dockside.relaunch', async () => {
        const c = this.connection();
        if (c && !(await c.request('run.relaunch', {})).relaunched) void vscode.window.showWarningMessage('The app is not running. Run it first.');
      }),
      r('dockside.backToApp', () => this.connection()?.request('run.closePreview', {})),
      r('dockside.showMetroOutput', () => this.showTab('Metro')),
      r('dockside.showBuildOutput', () => this.showTab('Build')),
      r('dockside.openOutputInTerminal', (kind?: ProcessKind) => this.openInTerminal(kind)),
      r('dockside.openRunLog', (kind?: ProcessKind) => this.openLog(kind)),
    ];
  }

  /** The events of a new daemon connection, and its current state. */
  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('events.subscribe', { topics: ['process/output'] }).catch(() => undefined);
    void connection.request('run.getState', {}).then((s) => {
      this.status.update({ run: s.run, metro: s.metro });
      this.lastState = s.run.state;
      this.terminals.metroChanged(s.metro);
    }, () => undefined);
    return vscode.Disposable.from(
      connection.on('run/state', (s) => this.runChanged(s)),
      connection.on('metro/state', (m) => {
        this.status.update({ metro: m });
        this.terminals.metroChanged(m);
      }),
      connection.on('run/buildNote', ({ text }) => text && this.terminals.build.note(text)),
      connection.on('process/started', (p) => this.terminals.started(p)),
      connection.on('process/output', (p) => this.terminals.output(p)),
      connection.on('process/exited', (p) => this.terminals.exited(p)),
      connection.on('log/nativeNote', ({ text }) => this.terminals.nativeNote(text)),
    );
  }

  daemonChanged(running: boolean): void {
    this.status.daemonChanged(running);
  }

  private connection(): RpcConnection | undefined {
    const d = this.daemon();
    if (d?.state.kind === 'running') return d.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  private async start(forceRebuild: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    await vscode.workspace.saveAll(false);
    await c.request('run.start', { forceRebuild });
  }

  private async deliver(method: 'run.reload' | 'run.openDevMenu', what: string): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const { delivered } = await c.request(method, {});
    if (!delivered) void vscode.window.showWarningMessage(`Could not ${what}: no bundler is running. Run the app first.`);
  }

  private runChanged(s: RunStatus): void {
    this.status.update({ run: s });
    const previous = this.lastState;
    this.lastState = s.state;
    if (s.state === 'failed' && previous !== 'failed') {
      this.terminals.build.line(`Run failed: ${s.message ?? ''}`);
      const actions = /React Native app/i.test(s.message ?? '') ? ['Open Settings'] : ['Show Build Output', 'Show Metro Output'];
      void vscode.window.showErrorMessage(s.message ?? 'The run failed.', ...actions).then((a) => {
        if (a === 'Open Settings') void vscode.commands.executeCommand('workbench.action.openSettings', 'dockside.app.root');
        else if (a === 'Show Build Output') this.showTab('Build');
        else if (a === 'Show Metro Output') this.showTab('Metro');
      });
    }
  }

  private async openInTerminal(kind?: ProcessKind): Promise<void> {
    const chosen = kind ?? (await pickKind('Show in a terminal the output of'));
    if (chosen) this.terminals.of(chosen).show(false);
  }

  private async openLog(kind?: ProcessKind): Promise<void> {
    const chosen = kind ?? (await pickKind('Open the log of'));
    if (!chosen) return;
    const file = this.terminals.of(chosen).logFile;
    if (!file) {
      void vscode.window.showInformationMessage(chosen === 'nativeLog' ? 'The native log is not written to a file: it is the system\'s own log.' : `No ${chosen} log yet: run the app first.`);
      return;
    }
    await vscode.window.showTextDocument(vscode.Uri.file(file), { preview: true });
  }

  dispose(): void {
    this.commands.forEach((c) => c.dispose());
    this.terminals.dispose();
    this.status.dispose();
  }
}

async function pickKind(placeHolder: string): Promise<ProcessKind | undefined> {
  return (await vscode.window.showQuickPick([
    { label: 'Metro', process: 'metro' as const },
    { label: 'Build', process: 'build' as const },
    { label: 'Native Logs', process: 'nativeLog' as const },
  ], { placeHolder }))?.process;
}
