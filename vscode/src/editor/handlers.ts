// The extension's answers to the daemon's `editor.*` requests (docs/vscode/foundations/daemon-protocol.md,
// "Reverse requests"). The code questions (previewCallCount, declaredProps, spreadsProps) are answered with the
// TypeScript compiler API (codeModel.ts, docs/vscode/foundations/editor-integration.md).
import * as fs from 'fs';
import * as vscode from 'vscode';
import type { RpcConnection } from '../rpc/connection';
import { CodeModel, libDirsFor, type SourceText } from './codeModel';

/** The text of a file as the editor has it (unsaved edits included), else as on disk. */
export const editorText: SourceText = {
  text: (file) => {
    const open = vscode.workspace.textDocuments.find((d) => d.uri.scheme === 'file' && d.uri.fsPath === file);
    if (open) return open.getText();
    try {
      return fs.readFileSync(file, 'utf8');
    } catch {
      return undefined;
    }
  },
  version: (file) => {
    const open = vscode.workspace.textDocuments.find((d) => d.uri.scheme === 'file' && d.uri.fsPath === file);
    if (open) return `editor-${open.version}`;
    try {
      return String(fs.statSync(file).mtimeMs);
    } catch {
      return '0';
    }
  },
};

/** The code model of the window: one per extension, its type checkers kept while it runs. */
export function createCodeModel(): CodeModel {
  return new CodeModel(editorText, libDirsFor(vscode.env.appRoot));
}

export function bindEditorRequests(
  connection: RpcConnection,
  secrets: vscode.SecretStorage,
  showTab: (tab: string) => Thenable<unknown>,
  code: CodeModel,
): vscode.Disposable {
  const subscriptions = [
    connection.onRequest('editor.previewCallCount', ({ path }) => ({ count: code.previewCallCount(path) })),
    connection.onRequest('editor.declaredProps', ({ path, line }) => ({ props: code.declaredProps(path, line) })),
    connection.onRequest('editor.spreadsProps', ({ path, line }) => ({ spreads: code.spreadsProps(path, line) })),
    connection.onRequest('editor.unsavedDocuments', ({ paths }) => {
      const wanted = new Set(paths ?? []);
      const documents = vscode.workspace.textDocuments
        .filter((d) => d.uri.scheme === 'file' && (wanted.size ? wanted.has(d.uri.fsPath) : d.isDirty))
        .map((d) => ({ path: d.uri.fsPath, text: d.getText() }));
      return { documents };
    }),
    connection.onRequest('editor.applyEdits', async ({ edits }) => {
      const edit = new vscode.WorkspaceEdit();
      for (const e of edits) {
        const range = new vscode.Range(e.range.start.line, e.range.start.character, e.range.end.line, e.range.end.character);
        edit.replace(vscode.Uri.file(e.path), range, e.newText);
      }
      const applied = await vscode.workspace.applyEdit(edit);
      // Saved, as the JetBrains plugin does after its write command, so Fast Refresh shows the change.
      if (applied) {
        const paths = new Set(edits.map((e) => e.path));
        for (const d of vscode.workspace.textDocuments) if (d.uri.scheme === 'file' && paths.has(d.uri.fsPath) && d.isDirty) await d.save();
      }
      return { applied };
    }),
    connection.onRequest('editor.openLocation', async ({ path, line, column }) => {
      const position = new vscode.Position(Math.max(0, line), Math.max(0, column ?? 0));
      await vscode.window.showTextDocument(vscode.Uri.file(path), { selection: new vscode.Range(position, position), preview: false });
      return {};
    }),
    connection.onRequest('editor.showTab', async ({ tab }) => {
      await showTab(tab);
      return {};
    }),
    connection.onRequest('editor.notify', async ({ level, title, text, actions }) => {
      const show = level === 'error' ? vscode.window.showErrorMessage : level === 'warning' ? vscode.window.showWarningMessage : vscode.window.showInformationMessage;
      const message = text ? `${title}: ${text}` : title;
      const labels = (actions ?? []).map((a) => a.label);
      const chosen = await show(message, ...labels);
      return { action: actions?.find((a) => a.label === chosen)?.id };
    }),
    connection.onRequest('editor.secret', async ({ key }) => ({ value: await secrets.get(secretKey(key)) })),
    connection.onRequest('editor.storeSecret', async ({ key, value }) => {
      if (value === undefined || value === null) await secrets.delete(secretKey(key));
      else await secrets.store(secretKey(key), value);
      return {};
    }),
    connection.onRequest('editor.readClipboard', async () => ({ text: await vscode.env.clipboard.readText() })),
    connection.onRequest('editor.writeClipboard', async ({ text }) => {
      await vscode.env.clipboard.writeText(text);
      return {};
    }),
  ];
  return vscode.Disposable.from(...subscriptions);
}

/** Where a secret the daemon names [key] is kept in VS Code's secret storage. */
export function secretKey(key: string): string {
  return `dockside.${key}`;
}
