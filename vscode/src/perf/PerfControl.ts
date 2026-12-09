// The Performance tab's commands (docs/vscode/understand/performance.md): Record / Stop the monitor, Profile Renders /
// Stop Profiling, Take Heap Baseline, Compare Heap, Clear, and Show Re-renders on the device. Each toggle has a context
// key kept from the daemon's perf/state, so the palette offers the right half. The results are the daemon's: the tab
// reads them from its events, whoever started them.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { HeapCompared, PerfState, RenderProfileResult } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';

export const PERF_RUNNING_CONTEXT = 'dockside.perfRunning';
export const RENDER_PROFILING_CONTEXT = 'dockside.renderProfiling';
export const RENDER_OUTLINES_CONTEXT = 'dockside.renderOutlines';

export class PerfControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private state: PerfState = { running: false, profiling: false, outlines: false };

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.startPerformanceRecording', () => this.simple('perf.start', true)),
      vscode.commands.registerCommand('dockside.stopPerformanceRecording', () => this.simple('perf.stop', false)),
      vscode.commands.registerCommand('dockside.clearPerformance', () => this.simple('perf.clear', false)),
      vscode.commands.registerCommand('dockside.profileRenders', () => this.profileRenders()),
      vscode.commands.registerCommand('dockside.stopRenderProfile', () => this.stopRenderProfile()),
      vscode.commands.registerCommand('dockside.takeHeapBaseline', () => this.baseline()),
      vscode.commands.registerCommand('dockside.compareHeap', () => this.compare()),
      vscode.commands.registerCommand('dockside.toggleRenderOutlines', (on?: unknown) => this.outlines(typeof on === 'boolean' ? on : !this.state.outlines)),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('perf.snapshot', {}).then((s) => this.setState(s), () => undefined);
    return connection.on('perf/state', (s) => this.setState(s));
  }

  daemonChanged(running: boolean): void {
    if (!running) this.setState({ running: false, profiling: false, outlines: false });
  }

  private setState(s: PerfState): void {
    this.state = { running: s.running, profiling: s.profiling, outlines: s.outlines };
    void vscode.commands.executeCommand('setContext', PERF_RUNNING_CONTEXT, s.running);
    void vscode.commands.executeCommand('setContext', RENDER_PROFILING_CONTEXT, s.profiling);
    void vscode.commands.executeCommand('setContext', RENDER_OUTLINES_CONTEXT, s.outlines);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  private async simple(method: 'perf.start' | 'perf.stop' | 'perf.clear', show: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    if (show) this.showTool('Performance');
    await c.request(method, {}).catch((e: Error) => void vscode.window.showWarningMessage(e.message));
  }

  async profileRenders(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Performance');
    const started = await c.request('perf.startRenderProfile', {}).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!started.ok) void vscode.window.showWarningMessage(started.error ?? 'Render profiling could not start.');
    return started.ok;
  }

  async stopRenderProfile(): Promise<RenderProfileResult | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    this.showTool('Performance');
    const result = await c.request('perf.stopRenderProfile', {}).catch((e: Error) => ({ error: e.message }) as RenderProfileResult);
    if (!result.profile) void vscode.window.showWarningMessage(result.error ?? 'The render profile could not be read.');
    return result;
  }

  /** A heap snapshot can take tens of seconds: both show a progress notification. */
  async baseline(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Performance');
    const done = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'Taking a heap baseline' },
      () => c.request('memory.baseline', {}).catch((e: Error) => ({ ok: false, error: e.message })));
    if (!done.ok) void vscode.window.showWarningMessage(done.error ?? 'The heap snapshot could not be taken.');
    else void vscode.window.showInformationMessage('Heap baseline taken. Use the app, then Compare Heap.');
    return done.ok;
  }

  async compare(): Promise<HeapCompared | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    this.showTool('Performance');
    const result = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'Comparing the heap with the baseline' },
      () => c.request('memory.compare', {}).catch((e: Error) => ({ error: e.message }) as HeapCompared));
    if (!result.growth) void vscode.window.showWarningMessage(result.error ?? 'The heap snapshot could not be taken.');
    return result;
  }

  private async outlines(on: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    await c.request('renders.setOutlines', { on }).catch((e: Error) => void vscode.window.showWarningMessage(e.message));
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
