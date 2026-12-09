// Write to Code for the Styles tab: plans the edit with styleWriter, applies it as one undoable WorkspaceEdit and
// saves, so Metro's Fast Refresh picks it up (the plugin's StyleCodeWriter saves the document too).
import * as path from 'node:path';
import ts from 'typescript';
import * as vscode from 'vscode';
import type { SourceLocation } from '../protocol/generated';
import { jsValue, overrideText, planStyleEdit, type ReadModule } from './styleWriter';

export interface WriteResult {
  /** The status line, as the plugin's: `Written to index.tsx:12 (inline style)`. */
  message: string;
  written: boolean;
}

/** The compiler options of the tsconfig (or jsconfig) nearest to [file], for path aliases such as `@/`. */
function optionsFor(file: string): ts.CompilerOptions {
  const config = ts.findConfigFile(path.dirname(file), ts.sys.fileExists, 'tsconfig.json') ?? ts.findConfigFile(path.dirname(file), ts.sys.fileExists, 'jsconfig.json');
  if (!config) return { allowJs: true, jsx: ts.JsxEmit.Preserve };
  const read = ts.readConfigFile(config, ts.sys.readFile);
  const parsed = ts.parseJsonConfigFileContent(read.config ?? {}, ts.sys, path.dirname(config));
  return { ...parsed.options, allowJs: true };
}

export async function writeStyleToCode(location: SourceLocation, overrides: Record<string, unknown>): Promise<WriteResult> {
  const name = `${path.basename(location.file)}:${location.line}`;
  const document = await vscode.workspace.openTextDocument(vscode.Uri.file(location.file)).then((d) => d, () => undefined);
  if (!document) return { message: 'The code that creates this element is not in the project.', written: false };
  if (document.isDirty) return { message: `Save ${path.basename(location.file)} first: the app runs the saved file, so its lines may not match.`, written: false };
  const changes = Object.fromEntries(Object.entries(overrides).map(([k, v]) => [k, v === null ? null : jsValue(overrideText(v))]));

  // Imported style sheets: resolved as the compiler would, read from the editor when open there.
  const options = optionsFor(location.file);
  const modules = new Map<string, string>();
  for (const d of vscode.workspace.textDocuments) if (d.uri.scheme === 'file') modules.set(d.uri.fsPath, d.getText());
  const readModule: ReadModule = (from, specifier) => {
    const resolved = ts.resolveModuleName(specifier, from, options, ts.sys).resolvedModule;
    if (!resolved || resolved.isExternalLibraryImport || /\.d\.ts$/.test(resolved.resolvedFileName)) return undefined;
    const file = path.normalize(resolved.resolvedFileName);
    const text = modules.get(file) ?? ts.sys.readFile(file);
    return text === undefined ? undefined : { path: file, text };
  };

  const plan = planStyleEdit(location.file, document.getText(), location.line, changes, readModule);
  if (!plan || !plan.edits.length) return { message: `The style of the element at ${name} could not be edited.`, written: false };

  const edit = new vscode.WorkspaceEdit();
  const touched = new Map<string, vscode.TextDocument>();
  for (const e of plan.edits) {
    const doc = touched.get(e.path) ?? (e.path === location.file ? document : await vscode.workspace.openTextDocument(vscode.Uri.file(e.path)));
    touched.set(e.path, doc);
    edit.replace(doc.uri, new vscode.Range(doc.positionAt(e.start), doc.positionAt(e.end)), e.text);
  }
  if (!(await vscode.workspace.applyEdit(edit, { isRefactoring: false }))) return { message: `The style of the element at ${name} could not be edited.`, written: false };
  for (const doc of touched.values()) await doc.save();
  return { message: `Written to ${name} (${plan.what})`, written: true };
}
