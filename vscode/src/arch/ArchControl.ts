// Ship → New Arch in VS Code (docs/vscode/ship/new-architecture.md; the plugin's ArchitecturePanel and its
// LegacyArchitectureInspection): the "Old architecture" hint on old React Native APIs as you type (the daemon's scan
// on the editor's text, so both IDEs match), and Check Again, which shows the tab and reads the report again.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';
import { shouldScan, useRange } from './arch';

const SETTING = 'dockside.arch.legacyApiHints';
export const LEGACY_ARCHITECTURE = 'dockside.legacyArchitecture';

export class ArchControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly diagnostics = vscode.languages.createDiagnosticCollection('dockside.arch');
  private readonly timers = new Map<string, ReturnType<typeof setTimeout>>();

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    /** Asks the tab to read the report again. */
    private readonly refreshView: () => void,
  ) {
    this.disposables.push(
      this.diagnostics,
      vscode.commands.registerCommand('dockside.checkNewArchitecture', () => this.checkAgain()),
      vscode.workspace.onDidOpenTextDocument((d) => void this.check(d)),
      vscode.workspace.onDidChangeTextDocument((e) => this.checkLater(e.document)),
      vscode.workspace.onDidCloseTextDocument((d) => this.forget(d.uri)),
      vscode.workspace.onDidChangeConfiguration((e) => { if (e.affectsConfiguration(SETTING)) this.checkAll(); }),
    );
  }

  bind(_connection: RpcConnection): vscode.Disposable {
    this.checkAll();
    return new vscode.Disposable(() => undefined);
  }

  private enabled(): boolean {
    return vscode.workspace.getConfiguration().get<boolean>(SETTING, true);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  private checkAll(): void {
    for (const d of vscode.workspace.textDocuments) void this.check(d);
  }

  private checkLater(d: vscode.TextDocument): void {
    if (d.uri.scheme !== 'file') return;
    const key = d.uri.toString();
    clearTimeout(this.timers.get(key));
    this.timers.set(key, setTimeout(() => {
      this.timers.delete(key);
      void this.check(d);
    }, 300));
  }

  private forget(uri: vscode.Uri): void {
    clearTimeout(this.timers.get(uri.toString()));
    this.timers.delete(uri.toString());
    this.diagnostics.delete(uri);
  }

  private async check(d: vscode.TextDocument): Promise<void> {
    const text = d.getText();
    if (d.uri.scheme !== 'file' || !this.enabled() || !shouldScan(d.languageId, d.uri.fsPath, text)) {
      this.diagnostics.delete(d.uri);
      return;
    }
    const c = this.connection();
    if (!c) return;
    const version = d.version;
    let uses;
    try {
      uses = (await c.request('arch.scanText', { path: d.uri.fsPath, text })).uses;
    } catch {
      return;
    }
    // Typed again or closed meanwhile: a newer check follows.
    if (d.isClosed || d.version !== version) return;
    this.diagnostics.set(d.uri, uses.filter((u) => u.line - 1 < d.lineCount).map((u) => {
      const line = d.lineAt(u.line - 1);
      const { start, end } = useRange(line.text, u.column, u.api);
      const diagnostic = new vscode.Diagnostic(new vscode.Range(u.line - 1, start, u.line - 1, end), `Old architecture: ${u.message}`, vscode.DiagnosticSeverity.Information);
      diagnostic.source = 'Dockside';
      diagnostic.code = LEGACY_ARCHITECTURE;
      return diagnostic;
    }));
  }

  private checkAgain(): void {
    this.showTool('New Arch');
    this.refreshView();
  }

  dispose(): void {
    for (const t of this.timers.values()) clearTimeout(t);
    for (const d of this.disposables) d.dispose();
  }
}
