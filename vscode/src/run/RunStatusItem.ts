// The run item in the status bar and the `dockside.isRunning` context key (docs/vscode/run-debug/run.md,
// "VS Code surface").
import * as vscode from 'vscode';
import type { MetroStatus, RunStatus } from '../protocol/generated';

export class RunStatusItem implements vscode.Disposable {
  private readonly item = vscode.window.createStatusBarItem('dockside.run', vscode.StatusBarAlignment.Left, 49);
  private run: RunStatus = { state: 'idle' };
  private metro: MetroStatus = { state: 'stopped', external: false };
  private daemonRunning = false;

  constructor() {
    this.item.name = 'Dockside Run';
    this.render();
  }

  daemonChanged(running: boolean): void {
    this.daemonRunning = running;
    if (!running) {
      this.run = { state: 'idle' };
      this.metro = { state: 'stopped', external: false };
    }
    this.render();
  }

  update(change: { run?: RunStatus; metro?: MetroStatus }): void {
    if (change.run) this.run = change.run;
    if (change.metro) this.metro = change.metro;
    this.render();
  }

  /** Something Stop would end: the pipeline, or a bundler Dockside started. */
  get isRunning(): boolean {
    return this.run.state === 'working' || this.run.state === 'launched'
      || (!this.metro.external && (this.metro.state === 'running' || this.metro.state === 'starting'));
  }

  private render(): void {
    void vscode.commands.executeCommand('setContext', 'dockside.isRunning', this.daemonRunning && this.isRunning);
    void vscode.commands.executeCommand('setContext', 'dockside.isLaunched', this.daemonRunning && this.run.state === 'launched');
    if (!this.daemonRunning) {
      this.item.hide();
      return;
    }
    const metro = this.metroText();
    switch (this.run.state) {
      case 'working':
        this.item.text = `$(loading~spin) ${this.run.step ?? 'Running…'}`;
        this.item.tooltip = `${this.run.step ?? 'Running the app'}\n${metro}\nClick to show the Build output.`;
        this.item.command = 'dockside.showBuildOutput';
        break;
      case 'launched':
        this.item.text = '$(debug-restart) Reload';
        this.item.tooltip = `${this.run.appId ?? 'The app'} runs on ${this.run.device?.name ?? 'the device'}.\n${metro}\nClick to reload JavaScript.`;
        this.item.command = 'dockside.reload';
        break;
      case 'failed':
        this.item.text = '$(error) Run failed';
        this.item.tooltip = `${this.run.message ?? 'The run failed.'}\nClick to show the Build output.`;
        this.item.command = 'dockside.showBuildOutput';
        break;
      default:
        this.item.text = '$(play) Run';
        this.item.tooltip = `Run the app on the selected device.\n${metro}`;
        this.item.command = 'dockside.run';
    }
    this.item.show();
  }

  private metroText(): string {
    const m = this.metro;
    switch (m.state) {
      case 'running': return `Metro on port ${m.port}${m.external ? ' (started outside Dockside)' : ''}`;
      case 'starting': return `Metro starting on port ${m.port}`;
      case 'failed': return `Metro failed: ${m.message ?? ''}`;
      default: return 'Metro not running';
    }
  }

  dispose(): void {
    this.item.dispose();
  }
}
