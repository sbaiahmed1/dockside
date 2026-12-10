// The Ship → Release tab's commands (docs/vscode/ship/store-checks.md, security-checks.md). Run Store Checks and Run
// Security Checks show the tab and run the checks in the daemon; the tab shows "Checking…" (or the daemon's
// `release/status`) meanwhile, and the findings from `release/storeChecks` or `release/securityChecks`.
// A finding opens its file at the line, an image in the image preview; a folder is not opened.
// App Size (docs/vscode/ship/app-size.md): Analyze Build… (a file or an .app / .xcarchive folder, also from the
// Explorer's context menu), Recent Builds (the daemon's `appSize.builds` in a QuickPick) and Analyze Again; the tab
// shows the report from `appSize/result`.
import * as os from 'node:os';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { AppSizeResult, ReleaseChecks } from '../protocol/generated';
import { CHECKS, type ChecksKind, isImage, type ReleaseRunState } from './checks';
import { APP_EXTENSIONS, buildDate, buildPath, fileName, type SizeRunState } from './size';

export class ReleaseControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly running = new Set<ChecksKind | 'size'>();

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (state: ReleaseRunState | SizeRunState) => void,
    private readonly root: () => string | undefined = () => vscode.workspace.workspaceFolders?.[0]?.uri.fsPath,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.runStoreChecks', () => this.check('store')),
      vscode.commands.registerCommand('dockside.runSecurityChecks', () => this.check('security')),
      vscode.commands.registerCommand('dockside.openFinding', (file: string, line: number) => openFinding(file, line)),
      vscode.commands.registerCommand('dockside.analyzeAppSize', (target?: vscode.Uri | string) => this.analyzeChosen(target)),
      vscode.commands.registerCommand('dockside.appSizeRecentBuilds', () => this.recentBuilds()),
      vscode.commands.registerCommand('dockside.analyzeAppSizeAgain', () => this.analyzeAgain()),
    );
  }

  private client(): DaemonClient | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  /** A path or a URI (the Explorer's menu), else the open dialog: files and, on macOS, .app and .xcarchive folders. */
  private async analyzeChosen(target?: vscode.Uri | string): Promise<AppSizeResult | undefined> {
    if (target) return this.analyze(typeof target === 'string' ? target : target.fsPath);
    const root = this.root();
    const chosen = await vscode.window.showOpenDialog({
      title: 'Built App',
      openLabel: 'Analyze',
      canSelectFiles: true,
      canSelectFolders: true,
      canSelectMany: false,
      defaultUri: root ? vscode.Uri.file(root) : undefined,
      filters: { Apps: APP_EXTENSIONS },
    });
    return chosen?.[0] ? this.analyze(chosen[0].fsPath) : undefined;
  }

  private async recentBuilds(): Promise<AppSizeResult | undefined> {
    const client = this.client();
    if (!client || client.state.kind !== 'running') return undefined;
    const { builds = [] } = await client.state.connection.request('appSize.builds', {});
    if (!builds.length) {
      const note = process.platform === 'darwin' ? '' : ' (iOS builds are only found on macOS)';
      void vscode.window.showInformationMessage(`No build found: build the app, or choose a file${note}.`, 'Analyze Build…')
        .then((a) => a && vscode.commands.executeCommand('dockside.analyzeAppSize'));
      return undefined;
    }
    const root = this.root();
    const picked = await vscode.window.showQuickPick(
      builds.map((b) => ({ label: fileName(b.path), description: buildDate(b.modified), detail: buildPath(b, root, os.homedir()), path: b.path })),
      { title: 'Recent Builds', placeHolder: 'A build of this project to analyze', matchOnDetail: true },
    );
    return picked ? this.analyze(picked.path) : undefined;
  }

  /** The last report's build, read again (also one an agent analyzed). */
  private async analyzeAgain(): Promise<AppSizeResult | undefined> {
    const client = this.client();
    if (!client || client.state.kind !== 'running') return undefined;
    const last = await client.state.connection.request('appSize.get', {});
    return last.report ? this.analyze(last.report.path) : this.analyzeChosen();
  }

  /** Answers the result (for tests), or undefined when the daemon is not running or an analysis is going on. */
  async analyze(path: string): Promise<AppSizeResult | undefined> {
    const client = this.client();
    if (!client || client.state.kind !== 'running') return undefined;
    this.showTool('Release');
    if (this.running.has('size')) return undefined;
    this.running.add('size');
    this.post({ kind: 'size', running: true, file: fileName(path) });
    let error: string | undefined;
    try {
      const result = await client.state.connection.request('appSize.analyze', { path });
      error = result.error ?? undefined;
      return result;
    } catch (e) {
      error = `${fileName(path)} could not be read: ${(e as Error).message}`;
      return { error };
    } finally {
      this.running.delete('size');
      this.post({ kind: 'size', running: false, file: fileName(path), error });
    }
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
