// The Storage tab's rules as data (docs/vscode/understand/storage.md; the plugin's StoragePanel and ValueEditDialog):
// what the picker lists, how a cell reads on one line, the status after SQL, and the text a value is edited as.
// Shared by the webview and the extension host; StorageValues in core decides how an edit is saved.
import type { AppFileInfo, StorageEntryInfo, StorageQueryResult, StorageStoreInfo } from '../protocol/generated';
import { decodeNested, summary } from '../state/json';

/** What the picker shows: a key-value store, a database, or the app's files. */
export type Source = { kind: 'store'; store: StorageStoreInfo } | { kind: 'db'; name: string } | { kind: 'files' };

/** A source's id, kept across a refresh: the store's kind and id, or the database's name. */
export function sourceKey(s: Source): string {
  if (s.kind === 'files') return 'files:';
  return s.kind === 'db' ? `db:${s.name}` : `${s.store.kind}:${s.store.id ?? ''}`;
}

export function sourceTitle(s: Source): string {
  if (s.kind === 'files') return 'Files';
  return s.kind === 'db' ? `SQLite · ${s.name}` : `${s.store.label} (${s.store.entries.length})`;
}

export function sources(stores: StorageStoreInfo[], databases: string[]): Source[] {
  return [...stores.map((store): Source => ({ kind: 'store', store })), ...databases.map((name): Source => ({ kind: 'db', name })), { kind: 'files' }];
}

export const fileName = (path: string) => path.slice(path.lastIndexOf('/') + 1);

/** The folder that holds [path]; "" for the app's data folder. */
export const parentOf = (path: string) => path.slice(0, Math.max(0, path.lastIndexOf('/')));

/** The status line of a folder. */
export const folderStatus = (folder: string, files: AppFileInfo[]) => `${folder || "The app's data folder"} · ${files.length} item(s)`;

export const NOTHING_FOUND = 'No Async Storage, MMKV, SecureStore or expo-sqlite in the app.';

export function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} kB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

export const byteSize = (text: string) => new TextEncoder().encode(text).length;

/** [text] as JSON when it is an object or an array (as core's StorageValues.json). */
export function jsonOf(text: string | null | undefined): unknown {
  const t = text?.trim();
  if (!t || !(t.startsWith('{') || t.startsWith('['))) return undefined;
  try {
    return JSON.parse(t);
  } catch {
    return undefined;
  }
}

/** The text a value is edited as: JSON indented, anything else unchanged. */
export function editable(value: string): string {
  const json = jsonOf(value);
  return json === undefined ? value : JSON.stringify(json, null, 2);
}

/** "store · type · size" under the key's name. */
export function entryMeta(store: StorageStoreInfo, e: StorageEntryInfo): string {
  return [store.label, e.type, e.value != null ? formatSize(byteSize(e.value)) : undefined].filter(Boolean).join(' · ');
}

/** What the details show instead of a tree, or undefined for a value to show. */
export function emptyValueText(value: string | null | undefined): string | undefined {
  if (value == null) return 'No value (null)';
  if (value === '') return 'Empty string';
  return undefined;
}

export interface Cell {
  text: string;
  /** muted: null, empty; key: a key-value store's key; type: its type column; number: a database's number. */
  cls?: 'muted' | 'key' | 'type' | 'number';
}

/**
 * A value on one line: JSON summed up (JSON inside strings decoded), NULL greyed, a database's numbers to the right
 * (the plugin's CellRenderer).
 */
export function cell(text: string | null | undefined, keyValue: boolean, column: number): Cell {
  if (text == null) return { text: keyValue ? 'null' : 'NULL', cls: 'muted' };
  if (keyValue && column === 0) return { text, cls: 'key' };
  if (keyValue && column === 2) return { text, cls: 'type' };
  const json = jsonOf(text);
  if (json !== undefined) return { text: summary(decodeNested(json), 200) };
  if (!keyValue && text.trim() !== '' && !Number.isNaN(Number(text))) return { text, cls: 'number' };
  if (text === '') return { text: 'empty', cls: 'muted' };
  return { text: text.replace(/\n/g, ' ').slice(0, 300) };
}

/** Rows read by SQL; a cell is null for NULL. */
export interface QueryRows {
  columns: string[];
  rows: (string | null)[][];
}

/** The rows of a query's answer (the generated type leaves out the defaults and the nulls). */
export function rowsOf(r: StorageQueryResult): QueryRows {
  return { columns: r.columns ?? [], rows: (r.rows ?? []) as (string | null)[][] };
}

/** The status after SQL: rows read, rows changed, or the error. */
export function queryStatus(r: StorageQueryResult): string {
  if (r.error) return r.error;
  if (r.changes != null) return `${r.changes} row(s) changed`;
  return `${r.rows?.length ?? 0} row(s)`;
}

export const TABLES_SQL = "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY name";

/** What a click on a table runs. */
export function tableSql(name: string): string {
  return `SELECT * FROM "${name.replace(/"/g, '""')}" LIMIT 100`;
}

/** The table a query reads, for the row's title. */
export function tableOf(sql: string): string | undefined {
  return /\bFROM\s+["`[]?([A-Za-z0-9_]+)/i.exec(sql)?.[1];
}

/** A database row as fields, JSON cells decoded (so they unfold). */
export function rowFields(columns: string[], row: (string | null)[]): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  columns.forEach((c, i) => {
    const v = row[i];
    out[c] = v == null ? null : decodeNested(jsonOf(v) ?? v);
  });
  return out;
}

/** The value of a key-value entry as a tree: JSON (inside strings too) decoded, or undefined for plain text. */
export function valueTree(value: string): unknown {
  const json = jsonOf(value);
  return json === undefined ? undefined : decodeNested(json);
}

/** The URI path of a value opened in an editor: /<kind>/<id or ->/<key>.json (or .txt when it is not JSON). */
export function valuePath(kind: string, id: string | undefined, key: string, json: boolean): string {
  return `/${kind}/${encodeURIComponent(id ?? '-')}/${encodeURIComponent(key)}.${json ? 'json' : 'txt'}`;
}

export function parseValuePath(path: string): { kind: string; id?: string; key: string } | undefined {
  const m = /^\/([^/]+)\/([^/]+)\/(.+)\.(json|txt)$/.exec(path);
  if (!m) return undefined;
  const id = decodeURIComponent(m[2]);
  return { kind: m[1], id: id === '-' ? undefined : id, key: decodeURIComponent(m[3]) };
}
