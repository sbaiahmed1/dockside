// Screenshots, screen recordings and the instant replay (docs/vscode/understand/recording.md). The daemon saves the
// files (~/Pictures/Dockside, ~/Movies/Dockside) and copies a screenshot to the clipboard, since VS Code's clipboard
// holds text only. A recording an agent starts through rn_record shows here too: the context key, the toolbar's
// stop button and the "REC" item follow `recording/state`.
import * as path from 'node:path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RecordingFile } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { savedText } from './texts';

export const SCREEN_RECORDING_CONTEXT = 'dockside.recording';

export class RecordingControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly rec = vscode.window.createStatusBarItem('dockside.recording', vscode.StatusBarAlignment.Left, 90);
  private recording = false;

  constructor(private readonly daemon: () => DaemonClient | undefined) {
    this.rec.name = 'Dockside Recording';
    this.rec.text = '$(circle-filled) REC';
    this.rec.tooltip = 'Recording the device screen. Click to stop and save it.';
    this.rec.command = 'dockside.stopScreenRecording';
    this.rec.backgroundColor = new vscode.ThemeColor('statusBarItem.errorBackground');
    this.disposables.push(
      this.rec,
      vscode.commands.registerCommand('dockside.screenshot', () => this.screenshot()),
      vscode.commands.registerCommand('dockside.startScreenRecording', () => this.start()),
      vscode.commands.registerCommand('dockside.stopScreenRecording', () => this.stop()),
      vscode.commands.registerCommand('dockside.toggleScreenRecording', () => (this.recording ? this.stop() : this.start())),
      vscode.commands.registerCommand('dockside.saveReplay', () => this.saveReplay()),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('recording.getState', {}).then(({ recording }) => this.setRecording(recording), () => undefined);
    return connection.on('recording/state', ({ recording }) => this.setRecording(recording));
  }

  daemonChanged(running: boolean): void {
    if (!running) this.setRecording(false);
  }

  private setRecording(on: boolean): void {
    this.recording = on;
    void vscode.commands.executeCommand('setContext', SCREEN_RECORDING_CONTEXT, on);
    if (on) this.rec.show();
    else this.rec.hide();
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  /** Saves a PNG and copies it; returns the file (tests). */
  async screenshot(): Promise<string | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const r = await c.request('recording.screenshot', { copy: true }).catch((e: Error) => ({ error: e.message }) as RecordingFile);
    return this.report(r, savedText('screenshot', r.copied));
  }

  async start(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    const r = await c.request('recording.start', {}).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!r.ok) void vscode.window.showWarningMessage(`Could not record: ${r.error ?? 'the screen recording did not start.'}`);
    return r.ok;
  }

  async stop(): Promise<string | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const r = await vscode.window.withProgress({ location: vscode.ProgressLocation.Window, title: 'Saving the recording' },
      () => c.request('recording.stop', {}).catch((e: Error) => ({ error: e.message }) as RecordingFile));
    return this.report(r, savedText('recording'));
  }

  async saveReplay(): Promise<string | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const r = await vscode.window.withProgress({ location: vscode.ProgressLocation.Window, title: 'Saving the replay' },
      () => c.request('recording.saveReplay', {}).catch((e: Error) => ({ error: e.message }) as RecordingFile));
    return this.report(r, savedText('replay'));
  }

  private report(r: RecordingFile, text: string): string | undefined {
    if (!r.path) {
      void vscode.window.showWarningMessage(`Could not save: ${r.error ?? 'nothing was saved.'}`);
      return undefined;
    }
    const file = r.path;
    void vscode.window.showInformationMessage(`${text}: ${path.basename(file)}`, 'Reveal', 'Open').then((choice) => {
      const uri = vscode.Uri.file(file);
      if (choice === 'Reveal') void vscode.commands.executeCommand('revealFileInOS', uri);
      else if (choice === 'Open') void vscode.env.openExternal(uri);
    });
    return file;
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
