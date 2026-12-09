// Accessibility outside the Accessibility tab (docs/vscode/inspect/accessibility.md): the checks as you type and
// the last audit's issues as diagnostics on the JSX that creates them (the plugin's AccessibilityJsxInspection and
// AuditIssueAnnotator), their quick fixes and "fix all", and the audit commands with their progress.
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { A11yAudited, A11yLocation } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { check, combine, type Edit, type Fix, fixesFor, parseJsx, problems, reactNativeImports, tagAt, tagNamedAt, type Tag } from './jsxA11y';

export const SOURCE = 'Dockside';
const LANGUAGES = new Set(['typescriptreact', 'javascriptreact', 'typescript', 'javascript']);
const SELECTOR: vscode.DocumentSelector = [...LANGUAGES].map((language) => ({ language, scheme: 'file' }));
const FIX_ALL = vscode.CodeActionKind.SourceFixAll.append('dockside');
/** The rules the code alone shows, for their references. */
const TYPING_RULES = ['pointer-down', 'missing-role', 'missing-label', 'keyboard-unreachable', 'image-label', 'no-font-scaling', 'max-font-scale',
  'placeholder-label', 'input-purpose', 'touch-only', 'adjustable-no-actions'];

type Scope = 'screen' | 'full' | 'all';
const TITLES: Record<Scope, string> = { screen: 'Accessibility: Run Audit', full: 'Accessibility: Run Full Audit', all: 'Accessibility: Audit Every Screen' };

function severityOf(s: string): vscode.DiagnosticSeverity {
  return s === 'error' ? vscode.DiagnosticSeverity.Error : s === 'warning' ? vscode.DiagnosticSeverity.Warning : vscode.DiagnosticSeverity.Information;
}

function isScript(file: string): boolean {
  return /\.[cm]?[jt]sx?$/i.test(file);
}

export class A11yControl implements vscode.CodeActionProvider, vscode.Disposable {
  static readonly kinds = [vscode.CodeActionKind.QuickFix, FIX_ALL];
  private readonly disposables: vscode.Disposable[] = [];
  private readonly diagnostics = vscode.languages.createDiagnosticCollection('dockside-accessibility');
  /** As you type, by document. */
  private readonly typing = new Map<string, vscode.Diagnostic[]>();
  /** The last audit's, by file. */
  private audit = new Map<string, vscode.Diagnostic[]>();
  private locations: A11yLocation[] = [];
  /** The short EN 301 549 / WCAG reference of each rule, from the daemon (the one table of them). */
  private readonly references = new Map<string, string>();
  private readonly timers = new Map<string, ReturnType<typeof setTimeout>>();
  private readonly progress = new vscode.EventEmitter<string | undefined>();

  constructor(private readonly daemon: () => DaemonClient | undefined, private readonly showTool: (tab: string) => void) {
    this.disposables.push(
      this.diagnostics,
      this.progress,
      vscode.languages.registerCodeActionsProvider(SELECTOR, this, { providedCodeActionKinds: A11yControl.kinds }),
      vscode.workspace.onDidOpenTextDocument((d) => this.checkNow(d)),
      vscode.workspace.onDidChangeTextDocument((e) => this.checkLater(e.document)),
      vscode.workspace.onDidCloseTextDocument((d) => {
        this.typing.delete(d.uri.toString());
        this.publish(d.uri);
      }),
      vscode.workspace.onDidChangeConfiguration((e) => { if (e.affectsConfiguration('dockside.accessibility.checkWhileTyping')) this.checkAll(); }),
      vscode.commands.registerCommand('dockside.a11y.audit', () => this.run('screen')),
      vscode.commands.registerCommand('dockside.a11y.fullAudit', () => this.run('full')),
      vscode.commands.registerCommand('dockside.a11y.auditAllScreens', () => this.run('all')),
      vscode.commands.registerCommand('dockside.a11y.cancel', () => this.connection()?.request('a11y.cancel', {})),
      vscode.commands.registerCommand('dockside.a11y.saveBaseline', () => this.saveBaseline()),
      vscode.commands.registerCommand('dockside.a11y.export', () => this.export()),
      vscode.commands.registerCommand('dockside.a11y.outline.toggle', () => this.toggleOutline()),
      vscode.commands.registerCommand('dockside.a11y.fixAllInFile', () => this.fixAllInFile()),
    );
    this.checkAll();
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('a11y.references', { rules: TYPING_RULES }).then((r) => {
      for (const ref of r.references) this.references.set(ref.rule, ref.short);
      this.checkAll();
    }, () => undefined);
    void connection.request('a11y.locations', {}).then((r) => this.located(r.locations), () => undefined);
    return vscode.Disposable.from(
      connection.on('a11y/locations', (r) => this.located(r.locations)),
      connection.on('a11y/task', (t) => this.progress.fire(t.text ?? undefined)),
    );
  }

  /** Without the daemon, the audit's issues go (the typing checks stay). */
  daemonChanged(running: boolean): void {
    if (!running) this.located([]);
  }

  private connection(): RpcConnection | undefined {
    const d = this.daemon();
    return d?.state.kind === 'running' ? d.state.connection : undefined;
  }

  // ---- Checks as you type

  private enabled(): boolean {
    return vscode.workspace.getConfiguration('dockside').get<boolean>('accessibility.checkWhileTyping', true);
  }

  private checkAll(): void {
    for (const d of vscode.workspace.textDocuments) this.checkNow(d);
  }

  private checkLater(document: vscode.TextDocument): void {
    const key = document.uri.toString();
    clearTimeout(this.timers.get(key));
    this.timers.set(key, setTimeout(() => {
      this.timers.delete(key);
      this.checkNow(document);
      // The audit's issues are on elements: found again in the changed text.
      if (this.locations.some((l) => l.file === document.uri.fsPath)) this.placeAudit();
    }, 300));
  }

  private checkNow(document: vscode.TextDocument): void {
    if (document.uri.scheme !== 'file' || !LANGUAGES.has(document.languageId)) return;
    const key = document.uri.toString();
    if (!this.enabled()) this.typing.delete(key);
    else {
      this.typing.set(key, check(document.fileName, document.getText()).map((p) => {
        const reference = this.references.get(p.rule);
        const d = new vscode.Diagnostic(
          new vscode.Range(document.positionAt(p.start), document.positionAt(p.end)),
          reference ? `${p.message} (${reference})` : p.message,
          vscode.DiagnosticSeverity.Warning,
        );
        d.source = SOURCE;
        d.code = p.rule;
        return d;
      }));
    }
    this.publish(document.uri);
  }

  // ---- The last audit's issues

  private located(locations: A11yLocation[]): void {
    this.locations = locations;
    this.placeAudit();
  }

  /** Each issue on the element that starts on its line, once per rule and element; what the typing checks report is left to them. */
  private placeAudit(): void {
    const before = [...this.audit.keys()];
    this.audit = new Map();
    const byFile = new Map<string, A11yLocation[]>();
    for (const l of this.locations) byFile.set(l.file, [...(byFile.get(l.file) ?? []), l]);
    for (const [file, found] of byFile) {
      const uri = vscode.Uri.file(file);
      const open = vscode.workspace.textDocuments.find((d) => d.uri.toString() === uri.toString());
      let text: string;
      try {
        text = open?.getText() ?? fs.readFileSync(file, 'utf8');
      } catch {
        continue;
      }
      const lineRange = (line: number) => {
        const lines = text.split('\n');
        const i = Math.min(Math.max(line - 1, 0), lines.length - 1);
        return new vscode.Range(i, 0, i, lines[i]?.length ?? 0);
      };
      const out: vscode.Diagnostic[] = [];
      const seen = new Set<string>();
      const script = isScript(file);
      const source = script ? parseJsx(file, text) : undefined;
      const imports = script ? reactNativeImports(text) : new Map<string, string>();
      for (const l of found) {
        let range: vscode.Range;
        if (source) {
          const tag = tagAt(source, l.line);
          if (!tag) continue;
          const start = tag.tagName.getStart(source);
          if (seen.has(`${l.rule}@${start}`)) continue; // the same rule on the same element (repeated elements)
          seen.add(`${l.rule}@${start}`);
          const component = imports.get(tag.tagName.getText(source));
          if (component && this.enabled() && problems(tag, component).some((p) => p.rule === l.rule)) continue;
          range = new vscode.Range(source.getLineAndCharacterOfPosition(start).line, source.getLineAndCharacterOfPosition(start).character,
            source.getLineAndCharacterOfPosition(tag.tagName.getEnd()).line, source.getLineAndCharacterOfPosition(tag.tagName.getEnd()).character);
        } else {
          range = lineRange(l.line);
        }
        const d = new vscode.Diagnostic(range, `Accessibility: ${l.title}. ${l.message} (${l.reference})`, severityOf(l.severity));
        d.source = SOURCE;
        d.code = l.rule;
        out.push(d);
      }
      this.audit.set(uri.toString(), out);
    }
    for (const key of new Set([...before, ...this.audit.keys()])) this.publish(vscode.Uri.parse(key));
  }

  private publish(uri: vscode.Uri): void {
    const key = uri.toString();
    this.diagnostics.set(uri, [...(this.typing.get(key) ?? []), ...(this.audit.get(key) ?? [])]);
  }

  // ---- Fixes

  /** Our diagnostics of [document] with the element each is on and its fixes. */
  private fixable(document: vscode.TextDocument, only?: readonly vscode.Diagnostic[]): { diagnostic: vscode.Diagnostic; fixes: Fix[] }[] {
    const ours = (only ?? this.diagnostics.get(document.uri) ?? []).filter((d) => d.source === SOURCE && typeof d.code === 'string');
    if (!ours.length || !isScript(document.fileName)) return [];
    const file = parseJsx(document.fileName, document.getText());
    return ours.map((diagnostic) => {
      const tag: Tag | undefined = tagNamedAt(file, document.offsetAt(diagnostic.range.start));
      return { diagnostic, fixes: tag ? fixesFor(diagnostic.code as string, tag, diagnostic.message) : [] };
    }).filter((f) => f.fixes.length);
  }

  private edit(document: vscode.TextDocument, edits: Edit[]): vscode.WorkspaceEdit {
    const edit = new vscode.WorkspaceEdit();
    for (const e of combine(edits)) edit.replace(document.uri, new vscode.Range(document.positionAt(e.start), document.positionAt(e.end)), e.text);
    return edit;
  }

  /** The first fix of every problem of the file, each element with its own value (a suggested label…). */
  private fixAll(document: vscode.TextDocument): { edit: vscode.WorkspaceEdit; count: number } | undefined {
    const all = this.fixable(document);
    if (!all.length) return undefined;
    return { edit: this.edit(document, all.flatMap((f) => f.fixes[0].edits)), count: all.length };
  }

  provideCodeActions(document: vscode.TextDocument, _range: vscode.Range, context: vscode.CodeActionContext): vscode.CodeAction[] {
    if (context.only && !context.only.contains(vscode.CodeActionKind.QuickFix)) {
      // `source.fixAll` (editor.codeActionsOnSave) or `source.fixAll.dockside`: the fix-all alone; other kinds: none.
      if (!context.only.contains(FIX_ALL) && !FIX_ALL.contains(context.only)) return [];
      const all = this.fixAll(document);
      if (!all) return [];
      const action = new vscode.CodeAction('Fix all accessibility problems in this file', FIX_ALL);
      action.edit = all.edit;
      return [action];
    }
    const actions: vscode.CodeAction[] = [];
    const families = new Set<string>();
    for (const { diagnostic, fixes } of this.fixable(document, context.diagnostics)) {
      fixes.forEach((fix, i) => {
        const action = new vscode.CodeAction(fix.title, vscode.CodeActionKind.QuickFix);
        action.diagnostics = [diagnostic];
        action.isPreferred = i === 0;
        action.edit = this.edit(document, fix.edits);
        actions.push(action);
        families.add(fix.family);
      });
    }
    // "Fix all … in this file", as the plugin's family fix: every fix of the same kind, each with its own value.
    if (families.size) {
      const everywhere = this.fixable(document);
      for (const family of families) {
        const same = everywhere.flatMap((f) => f.fixes.filter((x) => x.family === family).slice(0, 1));
        if (same.length < 2) continue;
        const action = new vscode.CodeAction(`Fix all: ${family} (${same.length} in this file)`, vscode.CodeActionKind.QuickFix);
        action.edit = this.edit(document, same.flatMap((f) => f.edits));
        actions.push(action);
      }
      const all = this.fixAll(document);
      if (all && all.count > 1) {
        const action = new vscode.CodeAction(`Fix all accessibility problems in this file (${all.count})`, vscode.CodeActionKind.QuickFix);
        action.edit = all.edit;
        actions.push(action);
      }
    }
    return actions;
  }

  private async fixAllInFile(): Promise<void> {
    const document = vscode.window.activeTextEditor?.document;
    const all = document && this.fixAll(document);
    if (!all) {
      void vscode.window.showInformationMessage('No accessibility problem to fix in this file.');
      return;
    }
    await vscode.workspace.applyEdit(all.edit);
  }

  // ---- Commands

  private async run(scope: Scope): Promise<A11yAudited | undefined> {
    const connection = this.connection();
    const title = TITLES[scope];
    if (!connection) {
      void vscode.window.showWarningMessage(`${title}: Dockside is not running.`);
      return undefined;
    }
    this.showTool('Accessibility');
    const long = scope !== 'screen';
    const result = await vscode.window.withProgress(
      { location: long ? vscode.ProgressLocation.Notification : vscode.ProgressLocation.Window, title, cancellable: long },
      async (report, token) => {
        const progress = this.progress.event((text) => text && report.report({ message: text }));
        const cancel = token.onCancellationRequested(() => void connection.request('a11y.cancel', {}).catch(() => undefined));
        try {
          return await connection.request('a11y.audit', { scope });
        } catch (e) {
          void vscode.window.showWarningMessage(`${title}: ${(e as Error).message}`);
          return undefined;
        } finally {
          progress.dispose();
          cancel.dispose();
        }
      },
    );
    if (result?.message) void vscode.window.showWarningMessage(result.message);
    else if (result?.stopped) void vscode.window.showInformationMessage(scope === 'full' ? 'Stopped. The device\'s settings were put back.' : 'Stopped.');
    return result;
  }

  private async saveBaseline(): Promise<void> {
    const connection = this.connection();
    if (!connection) return;
    const saved = await connection.request('a11y.saveBaseline', {});
    if (saved.path) void vscode.window.showInformationMessage(`Baseline saved to ${saved.path}. Later audits are compared with it.`);
    else void vscode.window.showWarningMessage('Run an audit first.');
  }

  private async export(): Promise<void> {
    const connection = this.connection();
    if (!connection) return;
    const state = await connection.request('a11y.get', {});
    if (!state.result) {
      void vscode.window.showWarningMessage('Run an audit first (Audit Every Screen covers the whole app).');
      return;
    }
    const folder = vscode.workspace.workspaceFolders?.[0]?.uri;
    const target = await vscode.window.showSaveDialog({
      title: 'Export Accessibility Report',
      defaultUri: folder ? vscode.Uri.joinPath(folder, 'accessibility-report.html') : undefined,
      filters: { 'HTML report': ['html'], JSON: ['json'], 'JUnit XML (CI)': ['xml'] },
    });
    if (!target) return;
    try {
      const exported = await connection.request('a11y.export', { path: target.fsPath });
      void vscode.window.showInformationMessage(`Report saved to ${path.basename(exported.path)}.`);
      if (exported.format === 'html') void vscode.env.openExternal(vscode.Uri.file(exported.path));
    } catch (e) {
      void vscode.window.showWarningMessage(`Could not export the report: ${(e as Error).message}`);
    }
  }

  private async toggleOutline(): Promise<void> {
    const connection = this.connection();
    if (!connection) return;
    const state = await connection.request('a11y.get', {});
    await connection.request('a11y.setOutlined', { on: !state.outlined });
  }

  dispose(): void {
    for (const t of this.timers.values()) clearTimeout(t);
    for (const d of this.disposables) d.dispose();
  }
}
