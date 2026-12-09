// The CPU profiler's commands (docs/vscode/understand/cpu-profiler.md): Profile CPU / Stop CPU Profile (one toggle
// through the dockside.cpuRecording context key, which TimelineControl keeps), Open CPU Profile… and Show File. The
// profile is the daemon's, so the Performance tab and the Timeline show the same one.
import * as path from 'node:path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { CpuCurrent } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';

export class CpuControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.startCpuProfile', () => this.start()),
      vscode.commands.registerCommand('dockside.stopCpuProfile', () => this.stop()),
      vscode.commands.registerCommand('dockside.openCpuProfile', (target?: unknown) => this.open(target instanceof vscode.Uri ? target : undefined)),
      vscode.commands.registerCommand('dockside.revealCpuProfile', () => this.reveal()),
    );
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  async start(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Performance');
    const started = await c.request('cpu.start', {}).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!started.ok) void vscode.window.showWarningMessage(started.error ?? 'Profiling could not start.');
    return started.ok;
  }

  async stop(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Performance');
    const stopped = await vscode.window.withProgress({ location: vscode.ProgressLocation.Window, title: 'Reading the CPU profile' },
      () => c.request('cpu.stop', {}).catch((e: Error) => ({ ok: false, error: e.message })));
    if (!stopped.ok) void vscode.window.showWarningMessage(stopped.error ?? 'The CPU profile could not be read.');
    return stopped.ok;
  }

  /** Opens a `.cpuprofile` (Dockside's or Chrome DevTools'); [target] skips the open dialog (tests). */
  async open(target?: vscode.Uri): Promise<CpuCurrent | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    if (!target) {
      const saved = (await c.request('cpu.current', {}).catch(() => undefined))?.profile?.file;
      const chosen = await vscode.window.showOpenDialog({
        title: 'Open CPU Profile',
        canSelectMany: false,
        defaultUri: saved ? vscode.Uri.file(path.dirname(saved)) : vscode.workspace.workspaceFolders?.[0]?.uri,
        filters: { 'CPU profile': ['cpuprofile', 'json'] },
      });
      target = chosen?.[0];
      if (!target) return undefined;
    }
    try {
      const loaded = await c.request('cpu.load', { path: target.fsPath });
      if (!loaded.profile) void vscode.window.showWarningMessage(loaded.error ?? `${path.basename(target.fsPath)} is not a CPU profile.`);
      else this.showTool('Performance');
      return loaded;
    } catch (e) {
      void vscode.window.showWarningMessage((e as Error).message);
      return undefined;
    }
  }

  /** Shows the profile's `.cpuprofile` file in the system's file manager. */
  async reveal(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const file = (await c.request('cpu.current', {}).catch(() => undefined))?.profile?.file;
    if (!file) {
      void vscode.window.showWarningMessage('Profile CPU first: there is no saved profile yet.');
      return;
    }
    await vscode.commands.executeCommand('revealFileInOS', vscode.Uri.file(file));
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
