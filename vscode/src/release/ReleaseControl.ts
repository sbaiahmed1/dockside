// The Ship → Release tab's commands (docs/vscode/ship/store-checks.md, security-checks.md). Run Store Checks and Run
// Security Checks show the tab and run the checks in the daemon; the tab shows "Checking…" (or the daemon's
// `release/status`) meanwhile, and the findings from `release/storeChecks` or `release/securityChecks`.
// A finding opens its file at the line, an image in the image preview; a folder is not opened.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { ReleaseChecks } from '../protocol/generated';
import { CHECKS, type ChecksKind, isImage, type ReleaseRunState } from './checks';

export class ReleaseControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly running = new Set<ChecksKind>();

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (state: ReleaseRunState) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.runStoreChecks', () => this.check('store')),
      vscode.commands.registerCommand('dockside.runSecurityChecks', () => this.check('security')),
      vscode.commands.registerCommand('dockside.openFinding', (file: string, line: number) => openFinding(file, line)),
    );
  }

  /** Answers the result (for tests), or undefined when the daemon is not running or a run is going on. */
  async check(kind: ChecksKind): Promise<ReleaseChecks | undefined> {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    this.showTool('Release');
    if (this.running.has(kind)) return undefined;
    this.running.add(kind);
    this.post({ kind, running: true });
    let error: string | undefined;
    try {
      const result = await client.state.connection.request(CHECKS[kind].run, {});
      error = result.error ?? undefined;
      return result;
    } catch (e) {
      error = `The checks failed: ${(e as Error).message}`;
      return { findings: [], notes: [], summary: '', error };
    } finally {
      this.running.delete(kind);
      this.post({ kind, running: false, error });
    }
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}

async function openFinding(file: string, line: number): Promise<void> {
  const uri = vscode.Uri.file(file);
  const stat = await Promise.resolve(vscode.workspace.fs.stat(uri)).catch(() => undefined);
  if (!stat || stat.type & vscode.FileType.Directory) return;
  if (isImage(file)) {
    await vscode.commands.executeCommand('vscode.open', uri);
    return;
  }
  const position = new vscode.Position(Math.max(0, line - 1), 0);
  const editor = await vscode.window.showTextDocument(uri, { selection: new vscode.Range(position, position), preview: true });
  editor.revealRange(new vscode.Range(position, position), vscode.TextEditorRevealType.InCenterIfOutsideViewport);
}
