// The Storage tab's commands (docs/vscode/understand/storage.md): Refresh, Add, Edit Value and Delete. The tab knows
// the store and key chosen: a command run from the palette asks it, and it runs the command again with them (the
// row's context menu gives them straight away). Edit Value opens the value in a real editor tab through the
// dockside-storage: file system: highlighting, folding and JSON checks come from VS Code, and saving stores it back
// (compact when it was stored compact: core's StorageValues, applied by the daemon).
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';
import { editable, fileName, jsonOf, parseValuePath, valuePath } from './values';

export const STORAGE_SCHEME = 'dockside-storage';

/** A command's target: a store, and a key of it. */
interface Target {
  kind?: unknown;
  id?: unknown;
  key?: unknown;
  label?: unknown;
}

interface Opened {
  /** The value as stored when the editor opened it (or last saved it). */
  original: string;
  mtime: number;
}

export class StorageControl implements vscode.Disposable, vscode.FileSystemProvider {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly opened = new Map<string, Opened>();
  private readonly changed = new vscode.EventEmitter<vscode.FileChangeEvent[]>();
  readonly onDidChangeFile = this.changed.event;

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    /** Tells the tab: refresh, add, edit, delete. */
    private readonly post: (action: string) => void,
  ) {
    this.disposables.push(
      this.changed,
      vscode.workspace.registerFileSystemProvider(STORAGE_SCHEME, this, { isCaseSensitive: true }),
      vscode.commands.registerCommand('dockside.refreshStorage', () => {
        this.showTool('Storage');
        this.post('refresh');
      }),
      vscode.commands.registerCommand('dockside.addStorageKey', (t?: Target) => this.add(t)),
      vscode.commands.registerCommand('dockside.editStorageValue', (t?: Target) => this.edit(t)),
      vscode.commands.registerCommand('dockside.deleteStorageKey', (t?: Target) => this.deleteKey(t)),
      vscode.commands.registerCommand('dockside.openAppFile', (t?: { path?: unknown; source?: unknown }) => this.openFile(t)),
      vscode.commands.registerCommand('dockside.saveAppFile', (t?: { path?: unknown; source?: unknown }, to?: vscode.Uri) => this.saveFile(t, to)),
    );
  }

  private connection(quiet = false): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    if (!quiet) void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  /** The target, or undefined after asking the tab for it. */
  private target(t: Target | undefined, action: string, needsKey: boolean): { kind: string; id?: string; key: string; label: string } | undefined {
    if (typeof t?.kind !== 'string' || (needsKey && typeof t.key !== 'string')) {
      this.showTool('Storage');
      this.post(action);
      return undefined;
    }
    return {
      kind: t.kind,
      id: typeof t.id === 'string' ? t.id : undefined,
      key: typeof t.key === 'string' ? t.key : '',
      label: typeof t.label === 'string' ? t.label : t.kind,
    };
  }

  private async add(t: Target | undefined): Promise<void> {
    const s = this.target(t, 'add', false);
    if (!s) return;
    const secure = s.kind === 'secureStore';
    const key = await vscode.window.showInputBox({
      title: `Add to ${s.label}`,
      prompt: secure ? 'Key to look up (SecureStore cannot list its keys)' : 'Key',
      validateInput: (v) => (v.trim() ? undefined : 'Enter a key'),
    });
    if (!key) return;
    const c = this.connection();
    if (!c) return;
    if (secure) {
      const r = await c.request('storage.watchSecureKey', { key }).catch((e: Error) => ({ ok: false, error: e.message }));
      if (!r.ok) void vscode.window.showWarningMessage(r.error ?? 'The key was not added.');
    } else {
      const value = await vscode.window.showInputBox({ title: `Add to ${s.label}`, prompt: `Value of ${key}` });
      if (value === undefined) return;
      await this.set(c, s.kind, s.id, key, value);
    }
    this.post('refresh');
  }

  /** The path given, or undefined after asking the tab for the file chosen. */
  private filePath(t: { path?: unknown; source?: unknown } | undefined, action: string): string | undefined {
    if (typeof t?.path === 'string') return t.path;
    this.showTool('Storage');
    this.post(action);
    return undefined;
  }

  /** A copy of the app's file on this computer. */
  private async copyFile(path: string, source: unknown, to?: string): Promise<vscode.Uri | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    const r = await c.request('storage.copyFile', { path, to, source: typeof source === 'string' ? source : undefined }).catch((e: Error) => ({ path: undefined, error: e.message }));
    if (r.path) return vscode.Uri.file(r.path);
    void vscode.window.showWarningMessage(r.error ?? `${path} could not be copied.`);
    return undefined;
  }

  /** Opens a read-only copy, in the editor that VS Code has for it (text, a picture). */
  private async openFile(t: { path?: unknown; source?: unknown } | undefined): Promise<void> {
    const path = this.filePath(t, 'openFile');
    const copy = path && await this.copyFile(path, t?.source);
    if (copy) await vscode.commands.executeCommand('vscode.open', copy);
  }

  private async saveFile(t: { path?: unknown; source?: unknown } | undefined, to: vscode.Uri | undefined): Promise<void> {
    const path = this.filePath(t, 'saveFile');
    if (!path) return;
    const folder = vscode.workspace.workspaceFolders?.[0]?.uri;
    const target = to instanceof vscode.Uri ? to : await vscode.window.showSaveDialog({
      title: 'Save File of the App', defaultUri: folder && vscode.Uri.joinPath(folder, fileName(path)),
    });
    const saved = target && await this.copyFile(path, t?.source, target.fsPath);
    if (!saved) return;
    void vscode.window.showInformationMessage(`Saved ${fileName(saved.path)}`, 'Reveal').then((choice) => {
      if (choice === 'Reveal') void vscode.commands.executeCommand('revealFileInOS', saved);
    });
  }

  private async deleteKey(t: Target | undefined): Promise<void> {
    const s = this.target(t, 'delete', true);
    if (!s) return;
    const answer = await vscode.window.showWarningMessage(`Remove ${s.key} from ${s.label}?`, { modal: true }, 'Delete');
    if (answer !== 'Delete') return;
    const c = this.connection();
    if (!c) return;
    await this.set(c, s.kind, s.id, s.key, null);
    this.post('refresh');
  }

  private async set(c: RpcConnection, kind: string, id: string | undefined, key: string, value: string | null, original?: string): Promise<string | undefined> {
    const r = await c.request('storage.set', { kind, id, key, value: value ?? undefined, original })
      .catch((e: Error) => ({ ok: false, error: e.message, value: undefined }));
    if (!r.ok) {
      void vscode.window.showWarningMessage(r.error ?? 'The app did not store the value.');
      return undefined;
    }
    return r.value ?? undefined;
  }

  private async edit(t: Target | undefined): Promise<void> {
    const s = this.target(t, 'edit', true);
    if (!s) return;
    const current = await this.read(s.kind, s.id, s.key);
    if (current === undefined) {
      void vscode.window.showWarningMessage(`${s.key} is no longer in ${s.label}.`);
      return;
    }
    const uri = vscode.Uri.from({ scheme: STORAGE_SCHEME, path: valuePath(s.kind, s.id, s.key, jsonOf(current) !== undefined) });
    this.opened.set(uri.toString(), { original: current, mtime: Date.now() });
    await vscode.window.showTextDocument(uri, { preview: false });
  }

  /** The key's value as the app has it now; undefined when the key is gone. */
  private async read(kind: string, id: string | undefined, key: string): Promise<string | undefined> {
    const c = this.connection(true);
    if (!c) return undefined;
    const r = await c.request('storage.list', {});
    const store = r.stores?.find((s) => s.kind === kind && (s.id ?? undefined) === id);
    const entry = store?.entries.find((e) => e.key === key);
    return entry ? entry.value ?? '' : undefined;
  }

  // The file system of opened values.

  private async openedOf(uri: vscode.Uri): Promise<Opened> {
    let o = this.opened.get(uri.toString());
    if (!o) {
      // Opened again after a reload of the window: read from the app.
      const p = parseValuePath(uri.path);
      const value = p && await this.read(p.kind, p.id, p.key);
      if (value === undefined) throw vscode.FileSystemError.FileNotFound(uri);
      o = { original: value, mtime: Date.now() };
      this.opened.set(uri.toString(), o);
    }
    return o;
  }

  async stat(uri: vscode.Uri): Promise<vscode.FileStat> {
    // The folders of the path (/<kind>/<id>) exist, so writing a value does not try to make them.
    if (!parseValuePath(uri.path)) return { type: vscode.FileType.Directory, ctime: 0, mtime: 0, size: 0 };
    const o = await this.openedOf(uri);
    return { type: vscode.FileType.File, ctime: o.mtime, mtime: o.mtime, size: Buffer.byteLength(editable(o.original)) };
  }

  async readFile(uri: vscode.Uri): Promise<Uint8Array> {
    return Buffer.from(editable((await this.openedOf(uri)).original));
  }

  async writeFile(uri: vscode.Uri, content: Uint8Array): Promise<void> {
    const p = parseValuePath(uri.path);
    if (!p) throw vscode.FileSystemError.FileNotFound(uri);
    const o = await this.openedOf(uri);
    const text = Buffer.from(content).toString('utf8');
    if (jsonOf(o.original) !== undefined && jsonOf(text) === undefined) {
      throw vscode.FileSystemError.NoPermissions('This is no longer valid JSON');
    }
    const c = this.connection();
    if (!c) throw vscode.FileSystemError.Unavailable('The Dockside daemon is not running.');
    const stored = await this.set(c, p.kind, p.id, p.key, text, o.original);
    if (stored === undefined) throw vscode.FileSystemError.Unavailable('The app did not store the value.');
    o.original = stored;
    o.mtime = Date.now();
    this.post('refresh');
  }

  watch(): vscode.Disposable {
    return new vscode.Disposable(() => undefined);
  }

  readDirectory(): [string, vscode.FileType][] {
    return [];
  }

  createDirectory(): void {
    throw vscode.FileSystemError.NoPermissions('Storage values are opened from the Storage tab.');
  }

  delete(): void {
    throw vscode.FileSystemError.NoPermissions('Delete keys from the Storage tab.');
  }

  rename(): void {
    throw vscode.FileSystemError.NoPermissions('Storage keys cannot be renamed.');
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
