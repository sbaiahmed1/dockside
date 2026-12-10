// The Ship → Bundle tab's commands (docs/vscode/ship/bundle-analysis.md). Analyze Bundle shows the tab and asks the
// daemon to build the running app's production bundle; the tab shows `bundle/status` meanwhile and the result from
// `bundle/analysis`. A file of the app's own code opens in the editor; files in node_modules do not.
import * as fs from 'node:fs';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { BundleResult } from '../protocol/generated';
import { type BundleRunState, projectFile } from './bundle';

export class BundleControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private running = false;

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (state: BundleRunState) => void,
    private readonly root: () => string | undefined = () => vscode.workspace.workspaceFolders?.[0]?.uri.fsPath,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.analyzeBundle', () => this.analyze()),
      vscode.commands.registerCommand('dockside.openBundleFile', (path: string) => this.open(path)),
    );
  }

  private async analyze(): Promise<BundleResult | undefined> {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    this.showTool('Bundle');
    if (this.running) return undefined;
    this.running = true;
    this.post({ running: true });
    try {
      return await client.state.connection.request('bundle.analyze', {});
    } finally {
      this.running = false;
      this.post({ running: false });
    }
  }

  private async open(path: string): Promise<boolean> {
    const file = projectFile(path, this.root());
    if (!file || !fs.existsSync(file)) return false;
    await vscode.window.showTextDocument(vscode.Uri.file(file), { preview: true });
    return true;
  }

  dispose(): void {
    for (const d of this.disposables) d.dispose();
  }
}
