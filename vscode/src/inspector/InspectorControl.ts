// Inspect Element outside the device view, and Follow Editor Cursor (docs/vscode/inspect/element-inspector.md).
// The device view's Inspect button and the `dockside.inspect.toggle` command both set the daemon's inspect mode, which an
// agent can switch too (rn_inspect_mode): the mode is the daemon's, told by `inspector/mode`. Following the cursor
// is the IDE's part of the plugin's ElementLocator: the extension finds the JSX tag under the cursor and the daemon
// selects the element it created.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';

/** Files that can hold JSX. The parser (the TypeScript package) is loaded at the first cursor move in one. */
const JSX_FILES = /\.(tsx|jsx|ts|js)$/i;

const FOLLOW = 'inspector.followEditorCursor';

export class InspectorControl implements vscode.Disposable {
  private inspecting = false;
  private lastKey?: string;
  private readonly status = vscode.window.createStatusBarItem('dockside.followStatus', vscode.StatusBarAlignment.Left, 40);
  private readonly disposables: vscode.Disposable[] = [];

  constructor(private readonly daemon: () => DaemonClient | undefined) {
    this.status.name = 'Dockside Follow Editor Cursor';
    this.status.command = 'dockside.inspect.followEditorCursor.toggle';
    this.disposables.push(
      this.status,
      vscode.commands.registerCommand('dockside.inspect.toggle', (on?: boolean) => this.setMode(on ?? !this.inspecting)),
      vscode.commands.registerCommand('dockside.inspect.followEditorCursor.toggle', async () => {
        const config = vscode.workspace.getConfiguration('dockside');
        await config.update(FOLLOW, !config.get<boolean>(FOLLOW, true), vscode.ConfigurationTarget.Global);
      }),
      vscode.window.onDidChangeTextEditorSelection((e) => void this.cursorMoved(e.textEditor)),
      vscode.window.onDidChangeActiveTextEditor(() => this.showStatus(undefined)),
      vscode.workspace.onDidChangeConfiguration((e) => {
        if (!e.affectsConfiguration(`dockside.${FOLLOW}`)) return;
        void this.connection()?.request('inspector.setFollow', { on: this.following() }).catch(() => undefined);
        if (!this.following()) this.showStatus(undefined);
        this.lastKey = undefined;
      }),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('inspector.setFollow', { on: this.following() }).catch(() => undefined);
    void connection.request('inspector.getState', {}).then(({ on }) => this.modeChanged(on), () => undefined);
    return vscode.Disposable.from(
      connection.on('inspector/mode', ({ on }) => this.modeChanged(on)),
      connection.on('inspector/followStatus', ({ text }) => this.showStatus(text ?? undefined)),
    );
  }

  daemonChanged(running: boolean): void {
    if (running) return;
    this.modeChanged(false);
    this.showStatus(undefined);
    this.lastKey = undefined;
  }

  private following(): boolean {
    return vscode.workspace.getConfiguration('dockside').get<boolean>(FOLLOW, true);
  }

  private async setMode(on: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    this.modeChanged((await c.request('inspector.setMode', { on })).on);
  }

  private modeChanged(on: boolean): void {
    this.inspecting = on;
    void vscode.commands.executeCommand('setContext', 'dockside.inspecting', on);
  }

  private async cursorMoved(editor: vscode.TextEditor): Promise<void> {
    const c = this.connection();
    const doc = editor.document;
    if (!c || !this.following() || doc.uri.scheme !== 'file' || !JSX_FILES.test(doc.fileName)) return;
    const { jsxTagAt } = await import('./jsx');
    const tag = jsxTagAt(doc.fileName, doc.getText(), doc.offsetAt(editor.selection.active));
    if (!tag) return;
    // Moving inside the same tag says nothing new (the daemon skips repeats too, after its debounce).
    const key = `${doc.fileName}:${tag.line}:${tag.column}`;
    if (key === this.lastKey) return;
    this.lastKey = key;
    void c.request('inspector.locateJsx', { file: doc.fileName, ...tag }).catch(() => undefined);
  }

  private showStatus(text: string | undefined): void {
    if (!text) {
      this.status.hide();
      return;
    }
    this.status.text = `$(inspect) ${text}`;
    this.status.tooltip = 'Dockside follows the editor cursor on the device. Click to stop following.';
    this.status.show();
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
