// Maestro flows recorded on the device and played through Dockside's input, and the mirror's Resync
// (docs/vscode/run-debug/mirror-and-test-recording.md). The daemon records what the device view sends (taps by what
// is under the finger, typing, buttons) and plays a flow's steps; this asks for the name, opens the saved file, and
// shows a run's progress and result.
import * as path from 'node:path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { TestResult } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { isFlowPath, recordingText, runResultText } from './flows';

export const TEST_RECORDING_CONTEXT = 'dockside.recordingTest';

export class TestingControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly rec = vscode.window.createStatusBarItem('dockside.testRecording', vscode.StatusBarAlignment.Left, 89);
  private readonly running = vscode.window.createStatusBarItem('dockside.testRun', vscode.StatusBarAlignment.Left, 88);
  private readonly log = vscode.window.createOutputChannel('Dockside Tests');
  private recording = false;

  constructor(private readonly daemon: () => DaemonClient | undefined) {
    this.rec.name = 'Dockside Test Recording';
    this.rec.tooltip = 'Recording a test: use the app on the device view. Click to stop and save it.';
    this.rec.command = 'dockside.stopRecordingTest';
    this.rec.backgroundColor = new vscode.ThemeColor('statusBarItem.errorBackground');
    this.running.name = 'Dockside Test Run';
    this.disposables.push(
      this.rec,
      this.running,
      this.log,
      vscode.commands.registerCommand('dockside.recordTest', () => this.start()),
      vscode.commands.registerCommand('dockside.stopRecordingTest', (name?: string) => this.stop(name)),
      vscode.commands.registerCommand('dockside.toggleTestRecording', () => (this.recording ? this.stop() : this.start())),
      vscode.commands.registerCommand('dockside.runTest', (target?: vscode.Uri | string) => this.run(target)),
      vscode.commands.registerCommand('dockside.resyncMirror', () => this.connection()?.request('mirror.resync', {})),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('test.getState', {}).then((s) => this.setRecording(s.recording, s.steps ?? 0), () => undefined);
    const subs = [
      connection.on('test/recording', (s) => this.setRecording(s.recording, s.steps ?? 0)),
      connection.on('test/progress', ({ text }) => {
        this.running.text = `$(sync~spin) ${text}`;
        this.running.tooltip = text;
        this.running.show();
      }),
    ];
    return { dispose: () => subs.forEach((s) => s.dispose()) };
  }

  daemonChanged(running: boolean): void {
    if (!running) {
      this.setRecording(false, 0);
      this.running.hide();
    }
  }

  private setRecording(on: boolean, steps: number): void {
    this.recording = on;
    void vscode.commands.executeCommand('setContext', TEST_RECORDING_CONTEXT, on);
    this.rec.text = recordingText(steps);
    if (on) this.rec.show();
    else this.rec.hide();
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  async start(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    await c.request('test.startRecording', {});
    void vscode.window.showInformationMessage('Recording a test: tap, swipe and type on the device view, then stop.');
  }

  /** Stops recording, asks for a name ([name] skips the prompt, for tests) and opens the saved flow; returns its path. */
  async stop(name?: string): Promise<string | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const recorded = await c.request('test.stopRecording', {});
    if (recorded.steps === 0) {
      void vscode.window.showInformationMessage('Nothing was recorded.');
      return undefined;
    }
    const chosen = name ?? await vscode.window.showInputBox({
      title: 'Save Test',
      prompt: `Name of the flow (saved in .maestro/), ${recorded.steps} ${recorded.steps === 1 ? 'step' : 'steps'}`,
      value: 'flow',
      validateInput: (v) => (v.trim() ? undefined : 'Give the flow a name.'),
    });
    if (chosen === undefined) {
      void vscode.window.showInformationMessage('The recorded test was not saved.');
      return undefined;
    }
    const saved = await c.request('test.save', { name: chosen });
    if (!saved.file) {
      void vscode.window.showWarningMessage(`Could not save the test: ${saved.error ?? 'nothing was written.'}`);
      return undefined;
    }
    await vscode.window.showTextDocument(vscode.Uri.file(saved.file), { preview: false });
    if (saved.warning) void vscode.window.showWarningMessage(`${path.basename(saved.file)}: ${saved.warning}`);
    return saved.file;
  }

  /** Plays a flow: [target], else one picked from the workspace's `.maestro` folders (the active one first). */
  async run(target?: vscode.Uri | string): Promise<TestResult | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const file = typeof target === 'string' ? target : target?.fsPath ?? await this.pick();
    if (!file) return undefined;
    const name = path.basename(file);
    this.log.appendLine(`Running ${file}`);
    this.running.text = `$(sync~spin) Running ${name}`;
    this.running.show();
    let result: TestResult;
    try {
      const editor = vscode.workspace.textDocuments.find((d) => d.uri.fsPath === file && d.isDirty);
      result = await c.request('test.run', editor ? { file, yaml: editor.getText() } : { file });
    } catch (e) {
      result = { passed: false, log: [], error: (e as Error).message };
    } finally {
      this.running.hide();
    }
    result.log.forEach((l) => this.log.appendLine(`  ${l}`));
    const text = runResultText(name, result);
    this.log.appendLine(text);
    const show = (choice?: string) => { if (choice === 'Show Log') this.log.show(true); };
    if (result.passed) void vscode.window.showInformationMessage(text, 'Show Log').then(show);
    else void vscode.window.showErrorMessage(text, 'Show Log').then(show);
    return result;
  }

  private async pick(): Promise<string | undefined> {
    const files = (await vscode.workspace.findFiles('**/.maestro/*.{yaml,yml}', '**/node_modules/**'))
      .map((u) => u.fsPath).filter(isFlowPath);
    const active = vscode.window.activeTextEditor?.document.uri.fsPath;
    if (active && isFlowPath(active) && !files.includes(active)) files.push(active);
    if (files.length === 0) {
      void vscode.window.showInformationMessage('No flows yet: record one with Record Test, or add a .yaml file to a .maestro folder.');
      return undefined;
    }
    files.sort((a, b) => (a === active ? -1 : b === active ? 1 : a.localeCompare(b)));
    const chosen = await vscode.window.showQuickPick(
      files.map((f) => ({ label: path.basename(f), description: vscode.workspace.asRelativePath(path.dirname(f)), file: f })),
      { title: 'Run Test', placeHolder: 'A Maestro flow to play on the device' },
    );
    return chosen?.file;
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
