// The Timeline's commands (docs/vscode/understand/timeline.md): Capture freezes the last 30 seconds, Record with CPU
// Profile profiles the JS thread until it is run again (Stop and Capture), and the zooms act on the tab's lanes. The
// daemon makes the capture, so they work before the tab was ever opened: it reads the last capture when it opens.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';

export const CPU_RECORDING_CONTEXT = 'dockside.cpuRecording';

export class TimelineControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private recording = false;

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (action: string) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.captureTimeline', () => this.capture()),
      vscode.commands.registerCommand('dockside.recordTimelineWithCpuProfile', () => (this.recording ? this.capture() : this.record())),
      vscode.commands.registerCommand('dockside.timelineZoomIn', () => this.zoom('zoomIn')),
      vscode.commands.registerCommand('dockside.timelineZoomOut', () => this.zoom('zoomOut')),
      vscode.commands.registerCommand('dockside.timelineWholeCapture', () => this.zoom('whole')),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('cpu.getState', {}).then(({ recording }) => this.setRecording(recording), () => undefined);
    return connection.on('cpu/state', ({ recording }) => this.setRecording(recording));
  }

  daemonChanged(running: boolean): void {
    if (!running) this.setRecording(false);
  }

  private setRecording(on: boolean): void {
    this.recording = on;
    void vscode.commands.executeCommand('setContext', CPU_RECORDING_CONTEXT, on);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  /** Stops a CPU recording first, so its calls are drawn under the lanes. */
  async capture(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    try {
      if (this.recording) {
        const stopped = await c.request('cpu.stop', {});
        if (!stopped.ok && stopped.error) void vscode.window.showWarningMessage(stopped.error);
      }
      await vscode.window.withProgress({ location: vscode.ProgressLocation.Window, title: 'Capturing the timeline' }, () => c.request('timeline.capture', {}));
      this.showTool('Timeline');
    } catch (e) {
      void vscode.window.showErrorMessage(`Could not capture the timeline: ${(e as Error).message}`);
    }
  }

  private async record(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const started = await c.request('cpu.start', {}).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!started.ok) {
      void vscode.window.showWarningMessage(started.error ?? 'Profiling could not start.');
      return;
    }
    this.showTool('Timeline');
    void vscode.window.showInformationMessage('Profiling the JS thread. Reproduce the problem, then run Record with CPU Profile again to stop and capture.');
  }

  private zoom(action: string): void {
    this.showTool('Timeline');
    this.post(action);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
