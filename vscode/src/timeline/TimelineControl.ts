// The Timeline's commands (docs/vscode/understand/timeline.md): Capture freezes the last 30 seconds, Record with CPU
// Profile profiles the JS thread until it is run again (Stop and Capture), and the zooms act on the tab's lanes. The
// daemon makes the capture, so they work before the tab was ever opened: it reads the last capture when it opens.
import * as path from 'node:path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';

export const CPU_RECORDING_CONTEXT = 'dockside.cpuRecording';
export const HAS_CAPTURE_CONTEXT = 'dockside.timelineHasCapture';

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
      vscode.commands.registerCommand('dockside.exportBugReport', (target?: unknown) => this.exportBugReport(target instanceof vscode.Uri ? target : undefined)),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('cpu.getState', {}).then(({ recording }) => this.setRecording(recording), () => undefined);
    void connection.request('timeline.current', {}).then(({ capture }) => this.setHasCapture(!!capture), () => undefined);
    return vscode.Disposable.from(
      connection.on('cpu/state', ({ recording }) => this.setRecording(recording)),
      connection.on('timeline/captured', () => this.setHasCapture(true)),
    );
  }

  daemonChanged(running: boolean): void {
    if (running) return;
    this.setRecording(false);
    this.setHasCapture(false);
  }

  private setRecording(on: boolean): void {
    this.recording = on;
    void vscode.commands.executeCommand('setContext', CPU_RECORDING_CONTEXT, on);
  }

  private setHasCapture(on: boolean): void {
    void vscode.commands.executeCommand('setContext', HAS_CAPTURE_CONTEXT, on);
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

  /**
   * Saves the last capture as one HTML file (the replay, every event, request details with credentials hidden),
   * then offers to reveal it or open it in the browser. [target] skips the save dialog (tests).
   */
  async exportBugReport(target?: vscode.Uri): Promise<string | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const { capture } = await c.request('timeline.current', {});
    if (!capture) {
      void vscode.window.showWarningMessage('Capture the timeline first.');
      return undefined;
    }
    if (!target) {
      const { name } = await c.request('timeline.bugReportName', { captureId: capture.captureId });
      const folder = vscode.workspace.workspaceFolders?.[0]?.uri;
      target = await vscode.window.showSaveDialog({
        title: 'Export Bug Report',
        defaultUri: folder ? vscode.Uri.joinPath(folder, name) : undefined,
        filters: { 'Bug report': ['html'] },
      });
      if (!target) return undefined;
    }
    try {
      const saved = await c.request('timeline.exportBugReport', { captureId: capture.captureId, path: target.fsPath });
      void vscode.window.showInformationMessage(`Saved ${path.basename(saved.path)}`, 'Reveal', 'Open in Browser').then((choice) => {
        const uri = vscode.Uri.file(saved.path);
        if (choice === 'Reveal') void vscode.commands.executeCommand('revealFileInOS', uri);
        else if (choice === 'Open in Browser') void vscode.env.openExternal(uri);
      });
      return saved.path;
    } catch (e) {
      void vscode.window.showWarningMessage(`Could not save: ${(e as Error).message}`);
      return undefined;
    }
  }

  private zoom(action: string): void {
    this.showTool('Timeline');
    this.post(action);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
