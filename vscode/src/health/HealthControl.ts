// Ship → Health in VS Code (docs/vscode/ship/expo-health-upgrade.md; the plugin's HealthPanel, ProjectHealthInspection,
// Run Expo Doctor and Upgrade Expo / React Native…).
// - Diagnostics `dockside.health` on package.json and app.json of an Expo app (node_modules/expo next to them), read
//   from the documents' text so a quick fix clears its diagnostic before the file is saved, with three quick fixes.
// - Commands: Run Expo Doctor (its output also in the "Dockside: Expo Doctor" channel), Upgrade (checks for newer
//   versions), the plan's package.json diff (VS Code's diff editor, the right side served on `dockside-upgrade:`), the
//   template diff, the release notes, and Apply and Install (the daemon writes package.json through the editor as one
//   undoable edit, saved, then installs; a notification follows it).
import * as fs from 'node:fs';
import * as path from 'node:path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { HealthIssue, HealthUpgrade } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { fixFor, issueSpan } from './healthJson';

const FILES = new Set(['package.json', 'app.json']);
const SELECTOR: vscode.DocumentSelector = [{ scheme: 'file', pattern: '**/{package,app}.json' }];
export const UPGRADE_SCHEME = 'dockside-upgrade';

type Placed = { range: vscode.Range; issue: HealthIssue };

export class HealthControl implements vscode.Disposable, vscode.CodeActionProvider, vscode.TextDocumentContentProvider {
  static readonly kinds = [vscode.CodeActionKind.QuickFix];
  private readonly disposables: vscode.Disposable[] = [];
  private readonly diagnostics = vscode.languages.createDiagnosticCollection('dockside.health');
  private readonly placed = new Map<string, Placed[]>();
  private readonly timers = new Map<string, ReturnType<typeof setTimeout>>();
  private readonly doctorLog = vscode.window.createOutputChannel('Dockside: Expo Doctor');
  /** The diff's right side, by URI. */
  private readonly after = new Map<string, string>();
  private readonly afterChanged = new vscode.EventEmitter<vscode.Uri>();
  readonly onDidChange = this.afterChanged.event;
  private installing?: { done: (u: HealthUpgrade) => void };

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly appRoot: () => string | undefined,
  ) {
    const watcher = vscode.workspace.createFileSystemWatcher('**/node_modules/expo/package.json');
    this.disposables.push(
      this.diagnostics,
      this.doctorLog,
      this.afterChanged,
      watcher,
      watcher.onDidChange(() => this.checkAll()),
      watcher.onDidCreate(() => this.checkAll()),
      watcher.onDidDelete(() => this.checkAll()),
      vscode.languages.registerCodeActionsProvider(SELECTOR, this, { providedCodeActionKinds: HealthControl.kinds }),
      vscode.workspace.registerTextDocumentContentProvider(UPGRADE_SCHEME, this),
      vscode.workspace.onDidOpenTextDocument((d) => this.check(d)),
      vscode.workspace.onDidChangeTextDocument((e) => this.checkLater(e.document)),
      vscode.workspace.onDidSaveTextDocument((d) => this.check(d)),
      vscode.workspace.onDidCloseTextDocument((d) => this.forget(d.uri)),
      vscode.commands.registerCommand('dockside.runExpoDoctor', () => this.runDoctor()),
      vscode.commands.registerCommand('dockside.upgrade', () => this.upgrade()),
      vscode.commands.registerCommand('dockside.healthShowDiff', () => this.showDiff()),
      vscode.commands.registerCommand('dockside.healthTemplateDiff', () => this.templateDiff()),
      vscode.commands.registerCommand('dockside.healthReleaseNotes', (url?: string) => this.releaseNotes(url)),
      vscode.commands.registerCommand('dockside.healthApply', () => this.apply()),
      vscode.commands.registerCommand('dockside.healthIssues', (uri?: vscode.Uri) => this.issuesOf(uri)),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    this.checkAll();
    return vscode.Disposable.from(
      connection.on('health/doctor', (d) => {
        if (d.state !== 'done') return;
        this.doctorLog.clear();
        this.doctorLog.appendLine(d.output ?? '');
        this.doctorLog.appendLine('');
        this.doctorLog.appendLine(d.summary ?? '');
      }),
      connection.on('health/upgrade', (u) => {
        if (u.state === 'installed' || u.state === 'failed' || u.state === 'none') this.installing?.done(u);
        // A new package.json: check it again.
        if (u.state === 'installed') this.checkAll();
      }),
    );
  }

  private connection(warn = true): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      if (warn) void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    return client.state.connection;
  }

  // Diagnostics

  /** package.json or app.json in a folder with node_modules/expo (the checks compare with that SDK). */
  private rootOf(document: vscode.TextDocument): string | undefined {
    if (document.uri.scheme !== 'file' || !FILES.has(path.basename(document.uri.fsPath))) return undefined;
    const root = path.dirname(document.uri.fsPath);
    return fs.existsSync(path.join(root, 'node_modules', 'expo', 'package.json')) ? root : undefined;
  }

  private openText(file: string): string | undefined {
    return vscode.workspace.textDocuments.find((d) => d.uri.scheme === 'file' && d.uri.fsPath === file)?.getText();
  }

  private checkAll(): void {
    const roots = new Set(vscode.workspace.textDocuments.map((d) => this.rootOf(d)).filter((r): r is string => !!r));
    for (const root of roots) void this.checkRoot(root);
  }

  private checkLater(document: vscode.TextDocument): void {
    const root = this.rootOf(document);
    if (!root) return;
    clearTimeout(this.timers.get(root));
    this.timers.set(root, setTimeout(() => void this.checkRoot(root), 300));
  }

  private check(document: vscode.TextDocument): void {
    const root = this.rootOf(document);
    if (root) void this.checkRoot(root);
  }

  /** Checks a folder with the open documents' text, and places the issues in the open package.json and app.json. */
  private async checkRoot(root: string): Promise<void> {
    const c = this.connection(false);
    if (!c) return;
    const pkg = path.join(root, 'package.json');
    const app = path.join(root, 'app.json');
    let issues: HealthIssue[];
    try {
      issues = (await c.request('health.check', { root, packageJson: this.openText(pkg), appJson: this.openText(app) })).issues;
    } catch {
      return;
    }
    for (const file of [pkg, app]) {
      const document = vscode.workspace.textDocuments.find((d) => d.uri.scheme === 'file' && d.uri.fsPath === file);
      if (!document) continue;
      const text = document.getText();
      const placed: Placed[] = [];
      for (const issue of issues.filter((i) => path.basename(i.file) === path.basename(file))) {
        const span = issueSpan(text, issue);
        if (span) placed.push({ issue, range: new vscode.Range(document.positionAt(span.offset), document.positionAt(span.offset + span.length)) });
      }
      this.placed.set(document.uri.toString(), placed);
      this.diagnostics.set(document.uri, placed.map(({ range, issue }) => {
        const d = new vscode.Diagnostic(range, issue.message, issue.error ? vscode.DiagnosticSeverity.Error : vscode.DiagnosticSeverity.Warning);
        d.source = 'Dockside';
        d.code = issue.kind;
        return d;
      }));
    }
  }

  private forget(uri: vscode.Uri): void {
    this.placed.delete(uri.toString());
    this.diagnostics.delete(uri);
  }

  /** The issues placed in a document (for tests). */
  private issuesOf(uri?: vscode.Uri): HealthIssue[] {
    return uri ? (this.placed.get(uri.toString()) ?? []).map((p) => p.issue) : [];
  }

  provideCodeActions(document: vscode.TextDocument, range: vscode.Range | vscode.Selection): vscode.CodeAction[] {
    const text = document.getText();
    const actions: vscode.CodeAction[] = [];
    const diagnostics = this.diagnostics.get(document.uri) ?? [];
    for (const { range: at, issue } of this.placed.get(document.uri.toString()) ?? []) {
      if (!at.intersection(range)) continue;
      const fix = fixFor(text, issue);
      if (!fix) continue;
      const action = new vscode.CodeAction(fix.title, vscode.CodeActionKind.QuickFix);
      action.diagnostics = diagnostics.filter((d) => d.range.isEqual(at) && d.message === issue.message);
      action.isPreferred = true;
      action.edit = new vscode.WorkspaceEdit();
      for (const ch of fix.changes) {
        action.edit.replace(document.uri, new vscode.Range(document.positionAt(ch.offset), document.positionAt(ch.offset + ch.length)), ch.content);
      }
      actions.push(action);
    }
    return actions;
  }

  // Commands

  private async runDoctor(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Health');
    await c.request('health.runDoctor', {});
    return true;
  }

  private async upgrade(): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.showTool('Health');
    await c.request('health.checkVersions', {});
    return true;
  }

  provideTextDocumentContent(uri: vscode.Uri): string {
    return this.after.get(uri.toString()) ?? '';
  }

  /** package.json now (the real file, unsaved text included) against it after the plan, in VS Code's diff editor. */
  private async showDiff(): Promise<boolean> {
    const c = this.connection();
    const root = this.appRoot();
    if (!c || !root) return false;
    const file = vscode.Uri.file(path.join(root, 'package.json'));
    const document = await vscode.workspace.openTextDocument(file);
    const { upgrade } = await c.request('health.get', {});
    const { text } = await c.request('health.applied', { packageJson: document.getText() });
    if (text == null || !upgrade.plan) {
      void vscode.window.showWarningMessage('Review an upgrade first: there is no plan to compare with.');
      return false;
    }
    const right = vscode.Uri.from({ scheme: UPGRADE_SCHEME, path: '/package.json', query: `to=${upgrade.plan.target}` });
    this.after.set(right.toString(), text);
    this.afterChanged.fire(right);
    await vscode.commands.executeCommand('vscode.diff', file, right, `Upgrade to ${upgrade.plan.target}: package.json`);
    return true;
  }

  /** React Native's template changes, as a .diff document. */
  private async templateDiff(): Promise<vscode.TextDocument | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const { text } = await c.request('health.nativeDiff', {});
    if (!text) {
      void vscode.window.showInformationMessage('This upgrade has no React Native template changes to show.');
      return undefined;
    }
    const document = await vscode.workspace.openTextDocument({ content: text, language: 'diff' });
    await vscode.window.showTextDocument(document, { preview: true });
    return document;
  }

  private async releaseNotes(url?: string): Promise<boolean> {
    if (!url || !/^https:\/\//.test(url)) return false;
    return vscode.env.openExternal(vscode.Uri.parse(url));
  }

  /** Writes the plan into package.json and installs, with a notification until the install ends. */
  private async apply(): Promise<HealthUpgrade | undefined> {
    const c = this.connection();
    if (!c || this.installing) return undefined;
    this.showTool('Health');
    const ended = new Promise<HealthUpgrade>((resolve) => { this.installing = { done: resolve }; });
    const result = await c.request('health.apply', {});
    if (!result.started) {
      this.installing = undefined;
      void vscode.window.showWarningMessage(result.message ?? 'Nothing to apply.');
      return undefined;
    }
    try {
      const u = await vscode.window.withProgress(
        { location: vscode.ProgressLocation.Notification, title: 'Upgrading: writing package.json, then installing (output in the Health tab)…' },
        () => ended,
      );
      if (u.state === 'installed' && u.ok) void vscode.window.showInformationMessage(`Upgraded to ${u.target}. The next Run rebuilds the app (native code changed).`);
      else if (u.state === 'installed') void vscode.window.showErrorMessage('The install failed: see its output in the Health tab. Undo in package.json puts the versions back.');
      else if (u.state === 'failed') void vscode.window.showErrorMessage(u.message ?? 'The upgrade failed.');
      return u;
    } finally {
      this.installing = undefined;
    }
  }

  dispose(): void {
    for (const t of this.timers.values()) clearTimeout(t);
    for (const d of this.disposables) d.dispose();
  }
}
