// Component previews outside the Previews tab (docs/vscode/inspect/component-previews.md): a "Show preview" lens
// above each `preview(…)` call (the plugin's gutter icon, PreviewLineMarkerProvider), and the commands that save
// or compare the baselines and run the Screen Tour (docs/vscode/ship/screen-tour.md), with their progress as a
// notification that can stop them.
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import { importsPreview, parse, previewCalls } from '../editor/codeModel';
import type { PreviewComparisons } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { tourMessage, tourQuestion } from './tour';

const SELECTOR: vscode.DocumentSelector = ['typescriptreact', 'javascriptreact', 'typescript', 'javascript'].map((language) => ({ language, scheme: 'file' }));

/** One lens per unqualified `preview(…)` call, in files that import dockside-preview. */
export class PreviewLenses implements vscode.CodeLensProvider {
  provideCodeLenses(document: vscode.TextDocument): vscode.CodeLens[] {
    const text = document.getText();
    if (!importsPreview(text)) return [];
    const file = parse(document.fileName, text);
    return previewCalls(file).map((call) => {
      const at = document.positionAt(call.getStart(file));
      return new vscode.CodeLens(new vscode.Range(at, at), {
        title: '$(play) Show preview',
        tooltip: 'Show this component alone on the device',
        command: 'dockside.preview.showAt',
        arguments: [document.uri, at.line],
      });
    });
  }
}

/**
 * A picture the daemon made (the matrix, a difference) as a data URL for the Previews tab. Only the daemon's
 * picture folder is read: the page can't ask for any other file.
 */
export async function previewImage(file: string): Promise<{ url: string }> {
  const real = fs.realpathSync(file);
  const folder = path.basename(path.dirname(real));
  if (!folder.startsWith('dockside-previews-') || path.dirname(path.dirname(real)) !== fs.realpathSync(os.tmpdir()) || path.extname(real) !== '.png') {
    throw new Error('Not a preview picture.');
  }
  return { url: `data:image/png;base64,${(await fs.promises.readFile(real)).toString('base64')}` };
}

export class PreviewControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly progress = new vscode.EventEmitter<{ task?: string | null; text?: string | null }>();

  /** [changed]: a file with previews was saved, so the app registers them again (the Previews tab refreshes). */
  constructor(private readonly daemon: () => DaemonClient | undefined, private readonly showTool: (tab: string) => void, changed: () => void) {
    this.disposables.push(
      vscode.workspace.onDidSaveTextDocument((d) => { if (importsPreview(d.getText())) changed(); }),
      this.progress,
      vscode.languages.registerCodeLensProvider(SELECTOR, new PreviewLenses()),
      vscode.commands.registerCommand('dockside.preview.showAt', (uri: vscode.Uri, line: number) => this.showAt(uri, line)),
      vscode.commands.registerCommand('dockside.preview.close', () => this.connection()?.request('preview.close', {})),
      vscode.commands.registerCommand('dockside.preview.saveBaseline', () => this.saveBaseline()),
      vscode.commands.registerCommand('dockside.preview.compareBaseline', () => this.compare()),
      vscode.commands.registerCommand('dockside.preview.stop', () => this.connection()?.request('preview.stop', {})),
      vscode.commands.registerCommand('dockside.tourSaveBaseline', () => this.tour('save')),
      vscode.commands.registerCommand('dockside.tourCompare', () => this.tour('compare')),
      vscode.commands.registerCommand('dockside.tourStop', () => this.connection()?.request('preview.stop', {})),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    return vscode.Disposable.from(
      connection.on('preview/task', (task) => this.progress.fire(task)),
      connection.on('preview/open', ({ preview }) => void vscode.commands.executeCommand('setContext', 'dockside.previewOpen', !!preview)),
    );
  }

  private connection(): RpcConnection | undefined {
    const d = this.daemon();
    return d?.state.kind === 'running' ? d.state.connection : undefined;
  }

  /** Saves the file (the app runs the saved file), then shows the preview whose call is on [line] (0-based). */
  private async showAt(uri: vscode.Uri, line: number): Promise<void> {
    const connection = this.connection();
    if (!connection) {
      void vscode.window.showWarningMessage('Could not show the preview: Dockside is not running.');
      return;
    }
    const document = await vscode.workspace.openTextDocument(uri);
    if (document.isDirty) await document.save();
    const result = await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Window, title: 'Showing the preview…' },
      () => connection.request('preview.showAt', { file: uri.fsPath, line: line + 1 }),
    ).then((r) => r, (e: Error) => ({ shown: false, message: e.message }));
    if (result.shown) this.showTool('Previews');
    else void vscode.window.showWarningMessage(`Could not show the preview: ${result.message ?? 'the app did not open it.'}`);
  }

  private async saveBaseline(): Promise<void> {
    const saved = await this.long('Previews: Save Baseline', (c) => c.request('preview.saveBaseline', {}));
    if (!saved) return;
    if (saved.stopped) void vscode.window.showInformationMessage('Stopped. The device\'s settings were put back.');
    else void vscode.window.showInformationMessage(`Saved ${saved.saved} preview pictures in ${saved.dir ?? '.dockside/previews'}.`);
  }

  private async compare(): Promise<void> {
    const compared = await this.long('Previews: Compare with Baseline', (c) => c.request('preview.compare', {}));
    if (!compared) return;
    this.showTool('Previews');
    const changed = compared.results.filter((r) => r.changed).length;
    void vscode.window.showInformationMessage(compared.stopped
      ? 'Stopped. The device\'s settings were put back.'
      : `${changed} of ${compared.results.length} previews changed: the Previews tab lists them.`);
  }

  /** Screen Tour: asks first (it takes minutes and changes the device), then runs with its progress. */
  private async tour(action: 'save' | 'compare'): Promise<PreviewComparisons | undefined> {
    const connection = this.connection();
    if (!connection) {
      void vscode.window.showWarningMessage('Screen Tour: Dockside is not running.');
      return undefined;
    }
    const plan = await connection.request('tour.plan', {}).catch(() => ({ routes: [], skipped: [] }));
    if (plan.routes.length) {
      const start = action === 'save' ? 'Save Baseline' : 'Compare';
      const answer = await vscode.window.showInformationMessage(tourQuestion(plan, action), { modal: true }, start);
      if (answer !== start) return undefined;
    }
    const title = action === 'save' ? 'Screen Tour: Save Baseline' : 'Screen Tour: Compare with Baseline';
    const result = await this.long(title, (c) => c.request(action === 'save' ? 'tour.saveBaseline' : 'tour.compare', {}));
    if (!result) return undefined;
    this.showTool('Previews');
    const message = tourMessage(result);
    if (!result.stopped && !plan.routes.length) void vscode.window.showWarningMessage(message);
    else void vscode.window.showInformationMessage(message);
    return result;
  }

  /** [run] under a notification that shows the daemon's progress and whose Cancel stops the task. */
  private async long<T>(title: string, run: (c: RpcConnection) => Promise<T>): Promise<T | undefined> {
    const connection = this.connection();
    if (!connection) {
      void vscode.window.showWarningMessage(`${title}: Dockside is not running.`);
      return undefined;
    }
    return vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title, cancellable: true }, async (report, token) => {
      const progress = this.progress.event(({ text }) => text && report.report({ message: text }));
      const cancel = token.onCancellationRequested(() => void connection.request('preview.stop', {}).catch(() => undefined));
      try {
        return await run(connection);
      } catch (e) {
        void vscode.window.showWarningMessage(`${title}: ${(e as Error).message}`);
        return undefined;
      } finally {
        progress.dispose();
        cancel.dispose();
      }
    });
  }

  dispose(): void {
    for (const d of this.disposables) d.dispose();
  }
}
