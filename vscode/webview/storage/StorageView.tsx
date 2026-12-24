// The Storage tab (docs/vscode/understand/storage.md; the plugin's StoragePanel): the app's Async Storage, MMKV,
// SecureStore and expo-sqlite databases. A source picker; for a key-value store a Key / Value / Type table with the
// chosen value below (a tree with JSON inside strings decoded, or Raw); for a database its tables, the rows of the one
// clicked (or of any SQL), and the chosen row as fields; for Files the app's folders, whose files open in the editor. Add, Edit Value and Delete go through StorageControl.
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { AppFileInfo, StorageEntryInfo, StorageQueryResult } from '../../src/protocol/generated';
import { allOpen, initialOpen } from '../../src/state/json';
import {
  cell, emptyValueText, fileName, folderStatus, formatSize, parentOf, rowsOf, type QueryRows, entryMeta, NOTHING_FOUND, queryStatus, rowFields, sourceKey, sources as sourcesOf, sourceTitle, tableOf, TABLES_SQL,
  tableSql, valueTree, type Source,
} from '../../src/storage/values';
import { command, on, onRaw, request, requestRaw } from '../bus';
import { ToolbarButton } from '../Toolbar';
import { StateTree } from '../state/StateTree';

const warn = (message: string) => void requestRaw('view.warn', { message });

export function StorageView({ active }: { active: boolean }) {
  const [all, setAll] = useState<Source[] | undefined>();
  const [chosen, setChosen] = useState<string | undefined>();
  const [status, setStatus] = useState<string | undefined>();
  const [key, setKey] = useState<string | undefined>();
  // A database: its tables, the SQL run and what it gave, the row chosen.
  const [tables, setTables] = useState<string[]>([]);
  const [table, setTable] = useState<string | undefined>();
  const [sql, setSql] = useState('');
  const [result, setResult] = useState<QueryRows | undefined>();
  const [row, setRow] = useState<number | undefined>();
  // The files: the folder shown, the one chosen in it, and how often Refresh was asked.
  const [folder, setFolder] = useState('');
  const [file, setFile] = useState<ListedFile | undefined>();
  /** Another device has other files, which may have the same names: they are listed anew from the top. */
  const [device, setDevice] = useState<string | undefined>();
  useEffect(() => {
    let last: string | undefined;
    void request('device.getState', {}).then((s) => { last ??= s.selected?.id; }, () => undefined);
    return on('device/selected', (e) => {
      if (e.device?.id === last) return;
      last = e.device?.id;
      setDevice(last);
      setFolder('');
      setFile(undefined);
    });
  }, []);
  const [reads, setReads] = useState(0);

  const source = all?.find((s) => sourceKey(s) === chosen);
  const store = source?.kind === 'store' ? source.store : undefined;
  const db = source?.kind === 'db' ? source.name : undefined;
  const entry = store?.entries.find((e) => e.key === key);
  const fields = useMemo(() => (result && row !== undefined && result.rows[row] ? rowFields(result.columns, result.rows[row]) : undefined), [result, row]);

  const refresh = useCallback(async () => {
    const r = await request('storage.list', {}).catch((e: Error) => ({ stores: undefined, databases: undefined, error: e.message }));
    setReads((n) => n + 1);
    if (!r.stores) {
      setStatus(r.error ?? 'The app is not connected, or its storage could not be read.');
      // Its files are read without it.
      setAll((a) => a ?? [{ kind: 'files' }]);
      setChosen((c) => c ?? 'files:');
      return;
    }
    const found = sourcesOf(r.stores, r.databases ?? []);
    setAll(found);
    setStatus(found.length > 1 ? undefined : NOTHING_FOUND);
    // The same source stays chosen (and with it the same key).
    setChosen((c) => (c && found.some((s) => sourceKey(s) === c) ? c : found[0] && sourceKey(found[0])));
  }, []);

  const opened = useRef(false);
  useEffect(() => {
    if (!active || opened.current) return;
    opened.current = true;
    void refresh();
  }, [active, refresh]);

  const run = useCallback(async (text: string) => {
    if (!db || !text.trim()) return;
    const r: StorageQueryResult = await request('storage.query', { db, sql: text }).catch((e: Error) => ({ error: `SQL error: ${e.message}` }));
    setStatus(queryStatus(r));
    if (!r.error) {
      setResult(r.changes != null ? undefined : rowsOf(r));
      setRow(undefined);
    }
  }, [db]);

  // A database chosen: its tables, then the first one's rows.
  useEffect(() => {
    setResult(undefined);
    setRow(undefined);
    setTables([]);
    setTable(undefined);
    if (!db) return;
    let live = true;
    void request('storage.query', { db, sql: TABLES_SQL }).then((r) => {
      if (!live) return;
      const names = rowsOf(r).rows.map((x) => x[0]).filter((x): x is string => !!x);
      setTables(names);
      if (names[0]) {
        setTable(names[0]);
        setSql(tableSql(names[0]));
      } else if (r.error) setStatus(r.error);
    }, (e: Error) => live && setStatus(e.message));
    return () => {
      live = false;
    };
  }, [db]);
  useEffect(() => {
    if (db && table) void run(tableSql(table));
  }, [db, table, run]);

  // The palette's commands ask the tab for the store and key chosen.
  const act = useRef<(action: string) => void>(() => undefined);
  act.current = (action) => {
    if (action === 'refresh') return void refresh();
    if (action === 'saveFile' || action === 'openFile') {
      if (source?.kind !== 'files' || !file || file.folder) return warn('Choose one of the app\'s files first.');
      return command(action === 'saveFile' ? 'dockside.saveAppFile' : 'dockside.openAppFile', { path: file.path, source: file.source });
    }
    if (!store) return warn('Choose Async Storage, an MMKV store or SecureStore first.');
    const target = { kind: store.kind, id: store.id, label: store.label };
    if (action === 'add') return command('dockside.addStorageKey', target);
    if (!entry) return warn('Choose a key first.');
    if (action === 'edit') return command('dockside.editStorageValue', { ...target, key: entry.key });
    if (action === 'delete') return command('dockside.deleteStorageKey', { ...target, key: entry.key });
  };
  useEffect(() => onRaw('view/storage', (p) => act.current((p as { action: string }).action)), []);

  return (
    <div className="storage">
      <div className="toolbar">
        <ToolbarButton icon="refresh" title="Refresh" onClick={() => void refresh()} />
        <ToolbarButton icon="add" title="Add (SecureStore: look up a key by name)" disabled={!store} onClick={() => act.current('add')} />
        <ToolbarButton icon="edit" title="Edit Value" disabled={!entry} onClick={() => act.current('edit')} />
        <ToolbarButton icon="trash" title="Delete" disabled={!entry} onClick={() => act.current('delete')} />
        {source?.kind === 'files' && <ToolbarButton icon="desktop-download" title="Save File As…" disabled={!file || file.folder} onClick={() => act.current('saveFile')} />}
        <select aria-label="Storage" className="storage-pick" value={chosen ?? ''} disabled={!all?.length}
          onChange={(e) => { setChosen(e.target.value); setKey(undefined); setStatus(undefined); }}>
          {!all?.length && <option value="">No storage</option>}
          {all?.map((s) => <option key={sourceKey(s)} value={sourceKey(s)}>{sourceTitle(s)}</option>)}
        </select>
      </div>
      {status && <p className="status muted" role="status">{status}</p>}
      {!source && !status && <p className="empty muted">Refresh to read the app's storage</p>}
      {store && (
        <KeyValues entries={store.entries} selected={key} onSelect={setKey} context={(e) => JSON.stringify({
          webviewSection: 'storageKey', preventDefaultContextMenuItems: true, kind: store.kind, id: store.id, label: store.label, key: e.key,
        })} onEdit={(e) => command('dockside.editStorageValue', { kind: store.kind, id: store.id, label: store.label, key: e.key })} />
      )}
      {store && entry && (
        <Details title={entry.key} meta={entryMeta(store, entry)} onClose={() => setKey(undefined)}>
          <ValueView value={entry.value} />
        </Details>
      )}
      {source?.kind === 'files' && <Files key={device ?? ''} folder={folder} reads={reads} selected={file?.path} onFolder={setFolder} onSelect={setFile} onStatus={setStatus} />}
      {db && (
        <div className="storage-db">
          <ul className="storage-tables" role="listbox" aria-label="Tables">
            <li className="muted storage-caption">Tables</li>
            {!tables.length && <li className="muted">No tables</li>}
            {tables.map((t) => (
              <li key={t} role="option" aria-selected={t === table} className={t === table ? 'selected' : undefined}
                onClick={() => { setSql(tableSql(t)); if (t === table) void run(tableSql(t)); else setTable(t); }}>{t}</li>
            ))}
          </ul>
          <Rows result={result} selected={row} onSelect={setRow} />
        </div>
      )}
      {db && (
        <form className="storage-sql" onSubmit={(e) => { e.preventDefault(); void run(sql); }}>
          <label htmlFor="storage-sql">SQL</label>
          <input id="storage-sql" value={sql} placeholder="SQL, e.g. SELECT * FROM notes" onChange={(e) => setSql(e.target.value)} />
          <button type="submit">Run</button>
        </form>
      )}
      {db && fields && row !== undefined && (
        <Details title={`Row ${row + 1}`} meta={[tableOf(sql), db].filter(Boolean).join(' · ')} onClose={() => setRow(undefined)}>
          <Fields value={fields} />
        </Details>
      )}
    </div>
  );
}

function KeyValues(props: {
  entries: StorageEntryInfo[];
  selected?: string;
  onSelect(key: string | undefined): void;
  onEdit(e: StorageEntryInfo): void;
  context(e: StorageEntryInfo): string;
}) {
  const { entries, selected, onSelect } = props;
  const onKey = (e: React.KeyboardEvent) => {
    const i = entries.findIndex((x) => x.key === selected);
    if (e.key === 'Escape') onSelect(undefined);
    else if (e.key === 'ArrowDown') onSelect(entries[Math.min(entries.length - 1, i + 1)]?.key);
    else if (e.key === 'ArrowUp') onSelect(entries[Math.max(0, i - 1)]?.key);
    else if (e.key === 'Enter' && i >= 0) props.onEdit(entries[i]);
    else return;
    e.preventDefault();
  };
  return (
    <div className="storage-table" tabIndex={0} onKeyDown={onKey} onClick={(e) => e.target === e.currentTarget && onSelect(undefined)}>
      <table>
        <thead><tr><th style={{ width: '30%' }}>Key</th><th>Value</th><th style={{ width: '15%' }}>Type</th></tr></thead>
        <tbody>
          {!entries.length && <tr><td colSpan={3} className="muted">No keys</td></tr>}
          {entries.map((e) => (
            <tr key={e.key} className={e.key === selected ? 'selected' : undefined} data-vscode-context={props.context(e)}
              onClick={() => onSelect(e.key)} onContextMenu={() => onSelect(e.key)} onDoubleClick={() => props.onEdit(e)} title={e.value?.slice(0, 500)}>
              {[e.key, e.value, e.type ?? ''].map((v, c) => <Cell key={c} text={v} keyValue column={c} />)}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** With whose it is, so that no file of another device is copied in its place. */
type ListedFile = AppFileInfo & { source?: string };

/** A folder of the app's files. A folder opens here, a file in the editor. */
function Files(props: {
  folder: string;
  /** Changes when the folder is to be read again. */
  reads: number;
  selected?: string;
  onFolder(path: string): void;
  onSelect(file: ListedFile | undefined): void;
  onStatus(text: string): void;
}) {
  const { folder, reads, selected, onFolder, onSelect, onStatus } = props;
  const [files, setFiles] = useState<ListedFile[]>([]);
  const [up, setUp] = useState(false);
  const shown = useRef<string | undefined>(undefined);
  const chosen = useRef(selected);
  chosen.current = selected;
  useEffect(() => {
    let live = true;
    if (shown.current !== folder) {
      setFiles([]);
      setUp(false);
      onSelect(undefined);
    }
    shown.current = folder;
    void request('storage.files', { path: folder }).catch((e: Error) => ({ files: undefined, source: undefined, error: e.message })).then((r) => {
      if (!live) return;
      const found = (r.files ?? []).map((f) => ({ ...f, source: r.source ?? undefined }));
      setFiles(found);
      // As it is listed now: the app may be another one.
      onSelect(found.find((f) => f.path === chosen.current));
      onStatus(r.error ?? folderStatus(folder, found));
    });
    return () => {
      live = false;
    };
  }, [folder, reads, onSelect, onStatus]);

  const open = (f: ListedFile) => (f.folder ? onFolder(f.path) : command('dockside.openAppFile', { path: f.path, source: f.source }));
  const goUp = () => onFolder(parentOf(folder));
  const choose = (f: ListedFile | undefined) => {
    setUp(false);
    onSelect(f);
  };
  const onKey = (e: React.KeyboardEvent) => {
    const i = files.findIndex((f) => f.path === selected);
    if (e.key === 'Escape') choose(undefined);
    else if (e.key === 'ArrowDown') choose(files[Math.min(files.length - 1, i + 1)]);
    else if (e.key === 'ArrowUp' && i <= 0 && folder) {
      choose(undefined);
      setUp(true);
    } else if (e.key === 'ArrowUp') choose(files[Math.max(0, i - 1)]);
    else if (e.key === 'Enter' && up) goUp();
    else if (e.key === 'Enter' && i >= 0) open(files[i]);
    else if (e.key === 'Backspace' && folder) goUp();
    else return;
    e.preventDefault();
  };
  return (
    <div className="storage-table" tabIndex={0} onKeyDown={onKey} onClick={(e) => e.target === e.currentTarget && choose(undefined)}>
      <table aria-label="Files" style={{ userSelect: 'none' }}>
        <thead><tr><th>Name</th><th style={{ width: 56 }}>Size</th><th style={{ width: 112 }}>Modified</th></tr></thead>
        <tbody>
          {folder && <tr className={up ? 'selected' : undefined} onClick={() => { onSelect(undefined); setUp(true); }} onDoubleClick={goUp}><td colSpan={3}>..</td></tr>}
          {files.map((f) => (
            <tr key={f.path} className={f.path === selected ? 'selected' : undefined} title={f.path} onClick={() => choose(f)} onDoubleClick={() => open(f)}
              onContextMenu={() => choose(f)}
              data-vscode-context={JSON.stringify({ webviewSection: f.folder ? 'appFolder' : 'appFile', preventDefaultContextMenuItems: true, path: f.path, source: f.source })}>
              <td>{fileName(f.path)}{f.folder ? '/' : ''}</td>
              <td className="cell-type">{f.folder ? '' : formatSize(f.size)}</td>
              <td className="cell-type">{new Date(f.modifiedMillis).toLocaleString(undefined, { dateStyle: 'short', timeStyle: 'short' })}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function Rows({ result, selected, onSelect }: { result?: QueryRows; selected?: number; onSelect(i: number | undefined): void }) {
  if (!result) return <div className="storage-table" />;
  return (
    <div className="storage-table" tabIndex={0} onKeyDown={(e) => { if (e.key === 'Escape') onSelect(undefined); }}>
      <table>
        <thead><tr>{result.columns.map((c) => <th key={c}>{c}</th>)}</tr></thead>
        <tbody>
          {!result.rows.length && <tr><td colSpan={Math.max(1, result.columns.length)} className="muted">No rows</td></tr>}
          {result.rows.map((r, i) => (
            <tr key={i} className={i === selected ? 'selected' : undefined} onClick={() => onSelect(i === selected ? undefined : i)}>
              {r.map((v, c) => <Cell key={c} text={v} keyValue={false} column={c} />)}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function Cell({ text, keyValue, column }: { text: string | null | undefined; keyValue: boolean; column: number }) {
  const c = cell(text, keyValue, column);
  return <td className={c.cls ? `cell-${c.cls}` : undefined}>{c.text}</td>;
}

function Details(props: { title: string; meta: string; onClose(): void; children: React.ReactNode }) {
  return (
    <section className="storage-details" aria-label="Details">
      <div className="storage-details-bar">
        <strong>{props.title}</strong>
        <span className="muted-inline">{props.meta}</span>
        <ToolbarButton icon="close" title="Close" onClick={props.onClose} />
      </div>
      {props.children}
    </section>
  );
}

/** A value: a tree when it is JSON (inside strings too), its text otherwise or when Raw is asked. */
function ValueView({ value }: { value: string | null | undefined }) {
  const [raw, setRaw] = useState(false);
  const tree = useMemo(() => (value ? valueTree(value) : undefined), [value]);
  const empty = emptyValueText(value);
  if (empty) return <p className="empty muted">{empty}</p>;
  return (
    <div className="storage-value">
      <div className="network-body-bar">
        {tree !== undefined && <button className="link-button" onClick={() => setRaw((x) => !x)}>{raw ? 'Tree' : 'Raw'}</button>}
        <button className="link-button" onClick={() => void requestRaw('view.copy', { text: value })}>Copy</button>
      </div>
      {tree !== undefined && !raw ? <Fields value={tree} /> : <pre className="network-raw">{value}</pre>}
    </div>
  );
}

/** A tree with its own folds, [depth] levels unfolded, and Expand / Collapse All (the App tab uses it too). */
export function Fields({ value, depth = 1 }: { value: unknown; depth?: number }) {
  const [open, setOpen] = useState<Set<string>>(() => initialOpen(value, depth));
  const [selected, setSelected] = useState<string | undefined>();
  // A new value is unfolded afresh; the same text after a refresh is the same value (memoized), so its folds stay.
  const first = useRef(true);
  useEffect(() => {
    if (first.current) first.current = false;
    else setOpen(initialOpen(value, depth));
  }, [value, depth]);
  return (
    <div className="storage-tree">
      <div className="storage-tree-bar">
        <ToolbarButton icon="expand-all" title="Expand All" onClick={() => setOpen(allOpen(value))} />
        <ToolbarButton icon="collapse-all" title="Collapse All" onClick={() => setOpen(new Set())} />
      </div>
      <StateTree value={value} open={open} onOpen={setOpen} selected={selected} onSelect={setSelected} label="Value" />
    </div>
  );
}
