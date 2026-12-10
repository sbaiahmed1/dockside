// The Ship → Localization tab's commands and state (docs/vscode/ship/translations.md; the plugin's LocalizationPanel
// and TranslationsView), and the "Not translated" diagnostic (its HardcodedTextInspection). The page sends every
// action through these commands, so the palette and the tab do the same thing and the long ones (Find Untranslated
// Text restarts the app twice) are not cut by the page's request timeout. The state is posted as `view/l10n`.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { L10nScan } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { hardcodedTexts } from './hardcodedText';
import { initialState, type L10nState, LANGUAGES, onScreenStatus, scanStatus, screenKey } from './l10n';

const LANGUAGES_OF_JSX = new Set(['typescriptreact', 'javascriptreact']);
const SETTING = 'dockside.l10n.hardcodedText';
export const HARDCODED_TEXT = 'dockside.hardcodedText';

export class L10nControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly diagnostics = vscode.languages.createDiagnosticCollection('dockside.l10n');
  private readonly timers = new Map<string, ReturnType<typeof setTimeout>>();
  private state: L10nState = initialState();
  /** The catalogs' files, to scan again when one changes on disk. */
  private files = new Set<string>();
  private rescanTimer?: ReturnType<typeof setTimeout>;

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (state: L10nState) => void,
  ) {
    const watcher = vscode.workspace.createFileSystemWatcher('**/*.{json,strings,xml,ts,tsx,js,jsx}');
    const changed = (uri: vscode.Uri) => { if (this.files.has(uri.fsPath)) this.rescanLater(); };
    this.disposables.push(
      this.diagnostics,
      watcher,
      watcher.onDidChange(changed),
      watcher.onDidDelete(changed),
      vscode.commands.registerCommand('dockside.switchLanguage', (locale?: string) => this.switchLanguage(locale)),
      vscode.commands.registerCommand('dockside.systemLanguage', () => this.systemLanguage()),
      vscode.commands.registerCommand('dockside.findUntranslatedText', (locale?: string) => this.findUntranslated(locale)),
      vscode.commands.registerCommand('dockside.checkPseudoLayout', () => this.checkPseudoLayout()),
      vscode.commands.registerCommand('dockside.togglePseudoText', (on?: boolean) => this.togglePseudo(on)),
      vscode.commands.registerCommand('dockside.refreshTranslations', () => this.refresh()),
      vscode.commands.registerCommand('dockside.translationsOnScreen', () => this.onScreen()),
      vscode.commands.registerCommand('dockside.l10n.setValue', (p: { catalogId: string; language: string; key: string; value: string; raw?: boolean }) => this.setValue(p)),
      vscode.commands.registerCommand('dockside.l10n.open', (p: { catalogId: string; language: string; key: string }) => this.open(p)),
      vscode.commands.registerCommand('dockside.l10n.openIssue', (file: string, line?: number) => this.openIssue(file, line)),
      vscode.workspace.onDidOpenTextDocument((d) => this.check(d)),
      vscode.workspace.onDidChangeTextDocument((e) => this.checkLater(e.document)),
      vscode.workspace.onDidCloseTextDocument((d) => this.diagnostics.delete(d.uri)),
      vscode.workspace.onDidChangeConfiguration((e) => { if (e.affectsConfiguration(SETTING)) this.checkAll(); }),
    );
    this.checkAll();
  }

  /** The page asks for the state when it opens (`view.l10n`). */
  current(): L10nState {
    return this.state;
  }

  bind(_connection: RpcConnection): vscode.Disposable {
    // A new daemon (or app) has no pseudo text on.
    this.change((s) => ({ ...s, screen: { ...s.screen, pseudo: false } }));
    return new vscode.Disposable(() => undefined);
  }

  private change(f: (s: L10nState) => L10nState): void {
    this.state = f(this.state);
    this.post(this.state);
  }

  private screen(change: Partial<L10nState['screen']>): void {
    this.change((s) => ({ ...s, screen: { ...s.screen, ...change } }));
  }

  private translations(change: Partial<L10nState['translations']>): void {
    this.change((s) => ({ ...s, translations: { ...s.translations, ...change } }));
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    return client.state.connection;
  }

  /** Runs a Screen tab action: [busy] meanwhile, its failure in the status line. */
  private async onScreenTab(working: string, action: (c: RpcConnection) => Promise<void>): Promise<void> {
    const c = this.connection();
    if (!c) return;
    this.showTool('Localization');
    if (this.state.screen.busy) return;
    this.screen({ busy: true, status: working });
    try {
      await action(c);
    } catch (e) {
      this.screen({ status: `Failed: ${(e as Error).message}` });
    } finally {
      this.screen({ busy: false });
    }
  }

  private async pickLanguage(locale: string | undefined, title: string): Promise<string | undefined> {
    if (locale) return locale.trim();
    const pick = vscode.window.createQuickPick();
    pick.title = title;
    pick.placeholder = 'A language tag, such as fr-FR (type any other)';
    const base = LANGUAGES.map((label) => ({ label }));
    pick.items = base;
    pick.onDidChangeValue((v) => {
      const typed = v.trim();
      pick.items = typed && !LANGUAGES.includes(typed) ? [{ label: typed, description: 'typed' }, ...base] : base;
    });
    return new Promise((resolve) => {
      pick.onDidAccept(() => {
        resolve(pick.selectedItems[0]?.label ?? (pick.value.trim() || undefined));
        pick.hide();
      });
      pick.onDidHide(() => {
        resolve(undefined);
        pick.dispose();
      });
      pick.show();
    });
  }

  private async switchLanguage(locale?: string): Promise<void> {
    const value = await this.pickLanguage(locale, 'Switch Language: the app restarts in it');
    if (!value) return;
    await this.onScreenTab(`Switching the app to ${value}…`, async (c) => {
      await c.request('deviceSettings.setLocale', { locale: value });
      this.screen({ status: `The app now runs in ${value}.` });
    });
  }

  private async systemLanguage(): Promise<void> {
    await this.onScreenTab('Following the system\'s language…', async (c) => {
      await c.request('deviceSettings.resetLocale', {});
      this.screen({ status: 'The app follows the system\'s language again.' });
    });
  }

  private async findUntranslated(locale?: string): Promise<void> {
    const value = await this.pickLanguage(locale, 'Find Untranslated Text: compare the screen in this language with now');
    if (!value) return;
    await this.onScreenTab(`Comparing the screen in ${value} with now (the app restarts twice)…`, async (c) => {
      const { texts } = await c.request('l10n.untranslated', { locale: value });
      this.screen({
        results: texts.map((t) => ({ text: `Not translated: "${t}"` })),
        status: texts.length ? `${texts.length} text(s) stay the same in ${value}.` : `Every text of the screen changes in ${value}.`,
      });
    });
  }

  private async checkPseudoLayout(): Promise<void> {
    await this.onScreenTab('Lengthening every text by 40%…', async (c) => {
      const { issues } = await c.request('l10n.pseudoLayout', {});
      const context = 'With pseudo-localized text (40% longer): ';
      this.screen({
        results: issues.map((i) => ({
          text: `${i.title}: ${i.message.startsWith(context) ? i.message.slice(context.length) : i.message}`,
          file: i.file ?? undefined,
          line: i.line ?? undefined,
        })),
        status: issues.length ? `${issues.length} problem(s) with longer text.` : 'No text is cut off or overlaps with 40% longer text.',
      });
    });
  }

  private async togglePseudo(on?: boolean): Promise<void> {
    const value = on ?? !this.state.screen.pseudo;
    const c = this.connection();
    if (!c) return;
    try {
      await c.request('l10n.setPseudo', { on: value });
      this.screen({ pseudo: value });
    } catch (e) {
      this.screen({ status: `Failed: ${(e as Error).message}` });
    }
  }

  private scanned(scan: L10nScan, status = scanStatus(scan)): void {
    this.files = new Set(scan.catalogs.flatMap((c) => c.languages.map((l) => l.file)));
    this.translations({ scan, status });
  }

  private async refresh(): Promise<L10nScan | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    this.translations({ busy: true, status: 'Reading the translation files…' });
    try {
      const scan = await c.request('l10n.scan', {});
      this.scanned(scan);
      return scan;
    } catch (e) {
      this.translations({ status: `Failed: ${(e as Error).message}` });
      return undefined;
    } finally {
      this.translations({ busy: false });
    }
  }

  private rescanLater(): void {
    clearTimeout(this.rescanTimer);
    this.rescanTimer = setTimeout(() => {
      if (this.state.translations.scan && !this.state.translations.busy) void this.refresh();
    }, 500);
  }

  private async onScreen(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    this.showTool('Localization');
    if (!this.state.translations.scan && !await this.refresh()) return;
    this.translations({ busy: true, status: 'Reading the texts on the device…' });
    try {
      const result = await c.request('l10n.onScreen', {});
      const keys = [...new Set(result.matches.map((m) => screenKey(m.catalogId, m.key)))];
      this.translations({ onScreen: { keys, notFound: result.notFound }, status: onScreenStatus(keys.length, result.matches, result.notFound) });
    } catch (e) {
      this.translations({ status: `Failed: ${(e as Error).message}` });
    } finally {
      this.translations({ busy: false });
    }
  }

  private async setValue(p: { catalogId: string; language: string; key: string; value: string; raw?: boolean }): Promise<boolean> {
    const c = this.connection();
    if (!c) return false;
    this.translations({ busy: true, status: `Writing ${p.key} (${p.language})…` });
    try {
      const result = await c.request('l10n.setValue', { catalogId: p.catalogId, language: p.language, key: p.key, value: p.value, raw: p.raw ?? false });
      const file = result.scan.catalogs.find((x) => x.id === p.catalogId)?.languages.find((l) => l.code === p.language)?.file;
      this.scanned(result.scan, result.written ? `Wrote ${p.key} (${p.language}) to ${file?.split(/[\\/]/).pop() ?? 'the file'}.` : `Could not write ${p.key} (${p.language}).`);
      return result.written;
    } catch (e) {
      this.translations({ status: `Failed: ${(e as Error).message}` });
      return false;
    } finally {
      this.translations({ busy: false });
    }
  }

  private async open(p: { catalogId: string; language: string; key: string }): Promise<void> {
    await this.connection()?.request('l10n.open', p);
  }

  private async openIssue(file: string, line?: number): Promise<void> {
    const position = new vscode.Position(Math.max(0, (line ?? 1) - 1), 0);
    await vscode.window.showTextDocument(vscode.Uri.file(file), { selection: new vscode.Range(position, position) });
  }

  // The "Not translated" diagnostic.

  private enabled(): boolean {
    return vscode.workspace.getConfiguration().get<boolean>(SETTING, true);
  }

  private checkAll(): void {
    for (const d of vscode.workspace.textDocuments) this.check(d);
  }

  private checkLater(d: vscode.TextDocument): void {
    if (!LANGUAGES_OF_JSX.has(d.languageId)) return;
    const key = d.uri.toString();
    clearTimeout(this.timers.get(key));
    this.timers.set(key, setTimeout(() => {
      this.timers.delete(key);
      this.check(d);
    }, 400));
  }

  private check(d: vscode.TextDocument): void {
    if (d.uri.scheme !== 'file' || !LANGUAGES_OF_JSX.has(d.languageId) || !this.enabled()) {
      this.diagnostics.delete(d.uri);
      return;
    }
    const found = hardcodedTexts(d.uri.fsPath, d.getText());
    this.diagnostics.set(d.uri, found.map((h) => {
      const diagnostic = new vscode.Diagnostic(new vscode.Range(d.positionAt(h.start), d.positionAt(h.end)), h.message, vscode.DiagnosticSeverity.Information);
      diagnostic.source = 'Dockside';
      diagnostic.code = HARDCODED_TEXT;
      return diagnostic;
    }));
  }

  dispose(): void {
    // Pseudo text is not left on the device when the extension goes.
    const client = this.daemon();
    if (this.state.screen.pseudo && client?.state.kind === 'running') void client.state.connection.request('l10n.setPseudo', { on: false }).catch(() => undefined);
    clearTimeout(this.rescanTimer);
    for (const t of this.timers.values()) clearTimeout(t);
    for (const d of this.disposables) d.dispose();
  }
}
