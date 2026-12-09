// The App tab (docs/vscode/understand/app-tab.md; the plugin's AppToolsPanel): the commands and panels the running app
// registered with command() and panel() from dockside-preview. The list on the left; on the right the chosen one's
// form (text, number, checkbox or choice list per argument) with Run, or its data with Read Again, and what came back
// as a tree. Double-click opens the line that registered it. Run App Command / Read App Panel from the palette land
// here too (AppToolsControl).
import { useCallback, useEffect, useRef, useState } from 'react';
import type { AppArgInfo, AppToolResult } from '../../src/protocol/generated';
import {
  type AppEntry, type AppToolsAction, doneText, entriesOf, entryKey, formError, initialText, NOT_CONNECTED, NOTHING_REGISTERED, NOTHING_RETURNED, REGISTER_HINT, resultValue,
} from '../../src/apptools/args';
import { command, on, onRaw, request } from '../bus';
import { ToolbarButton } from '../Toolbar';
import { Fields } from '../storage/StorageView';

/** The palette's action, kept until the tab is there to take it (the tab may mount after it was posted). */
let pending: AppToolsAction | undefined;
let take: ((a: AppToolsAction) => void) | undefined;
onRaw('view/appTools', (p) => {
  const a = p as AppToolsAction;
  if (take) take(a);
  else pending = a;
});

type Shown = { key: string; value?: unknown; error?: string; status?: string; busy: boolean };

export function AppToolsView({ active }: { active: boolean }) {
  const [entries, setEntries] = useState<AppEntry[] | undefined>();
  const [empty, setEmpty] = useState(NOT_CONNECTED);
  const [selected, setSelected] = useState<string | undefined>();
  const [texts, setTexts] = useState<Record<string, string>>({});
  const [shown, setShown] = useState<Shown | undefined>();
  const entry = entries?.find((e) => entryKey(e) === selected);
  const latest = useRef<{ entries?: AppEntry[] }>({});
  latest.current.entries = entries;
  const call = useRef(0);

  const refresh = useCallback(async (): Promise<AppEntry[] | undefined> => {
    const r = await request('appTools.list', {}).catch((e: Error) => ({ error: e.message, commands: undefined, panels: undefined }));
    if (r.error || !r.commands) {
      setEntries(undefined);
      setEmpty(r.error === NOT_CONNECTED || !r.error ? NOT_CONNECTED : r.error);
      return undefined;
    }
    const found = entriesOf(r.commands, r.panels);
    setEntries(found);
    setEmpty(NOTHING_REGISTERED);
    return found;
  }, []);

  const act = useCallback(async (e: AppEntry, values: Record<string, string>) => {
    const key = entryKey(e);
    const args = e.kind === 'command' ? e.item.args ?? [] : [];
    const wrong = formError(args, values);
    if (wrong) return setShown({ key, error: wrong, busy: false });
    const token = ++call.current;
    setShown((s) => ({ key, value: s?.key === key ? s.value : undefined, status: e.kind === 'command' ? 'Running…' : 'Reading…', busy: true }));
    const r: AppToolResult = await (e.kind === 'command'
      ? request('appTools.run', { name: e.item.name, args: values })
      : request('appTools.read', { name: e.item.name })
    ).catch((x: Error) => ({ ok: false, error: x.message }));
    if (token !== call.current) return;
    setShown(r.ok ? { key, value: resultValue(r.value), status: doneText(e.kind), busy: false } : { key, error: r.error ?? 'Failed.', busy: false });
  }, []);

  const select = useCallback((e: AppEntry | undefined, values?: Record<string, string>) => {
    call.current++;
    setSelected(e && entryKey(e));
    setShown(undefined);
    if (!e) return;
    const start = Object.fromEntries((e.kind === 'command' ? e.item.args ?? [] : []).map((a) => [a.name, initialText(a)]));
    setTexts({ ...start, ...values });
    if (e.kind === 'panel') void act(e, {});
  }, [act]);

  // The palette's Run App Command / Read App Panel: chosen in the list, then run here.
  useEffect(() => {
    take = (a) => {
      if (a.action === 'refresh') return void refresh();
      void (async () => {
        const list = latest.current.entries?.some((e) => e.item.name === a.name) ? latest.current.entries : await refresh();
        const e = list?.find((x) => x.item.name === a.name && x.kind === (a.action === 'run' ? 'command' : 'panel'));
        if (!e) return;
        if (a.action === 'run') {
          select(e, a.args);
          void act(e, a.args);
        } else select(e);
      })();
    };
    if (pending) {
      const a = pending;
      pending = undefined;
      take(a);
    }
    return () => { take = undefined; };
  }, [refresh, select, act]);

  // Read when first shown, and again when the app connects: it registers them as its modules load, some after the
  // first screen, so once more a moment later (as the plugin does).
  const opened = useRef(false);
  useEffect(() => {
    if (!active || opened.current) return;
    opened.current = true;
    void refresh();
  }, [active, refresh]);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    let was: boolean | undefined;
    // canAttach is "the app is connected" (DebuggerDomain).
    const off = on('debugger/state', (s) => {
      if (s.canAttach === was) return;
      was = s.canAttach;
      if (timer) clearTimeout(timer);
      if (!s.canAttach) {
        setEntries(undefined);
        setEmpty(NOT_CONNECTED);
        return;
      }
      void refresh();
      timer = setTimeout(() => void refresh(), 2500);
    });
    return () => { off(); if (timer) clearTimeout(timer); };
  }, [refresh]);

  const open = (e: AppEntry) => {
    const l = e.item.location;
    if (l) command('dockside.openSource', l.file, l.line, l.column);
  };

  const onKey = (ev: React.KeyboardEvent) => {
    if (!entries?.length) return;
    const i = entries.findIndex((e) => entryKey(e) === selected);
    if (ev.key === 'ArrowDown' || ev.key === 'ArrowUp') {
      ev.preventDefault();
      const next = ev.key === 'ArrowDown' ? Math.min(entries.length - 1, i + 1) : Math.max(0, i < 0 ? 0 : i - 1);
      select(entries[next]);
    } else if (ev.key === 'Enter' && entry) {
      open(entry);
    } else if (ev.key === 'Escape') {
      select(undefined);
    }
  };

  const result = shown?.key === selected ? shown : undefined;
  return (
    <div className="apptools">
      <div className="toolbar">
        <ToolbarButton icon="refresh" title="Refresh: read the app's commands and panels again" onClick={() => void refresh()} />
      </div>
      <div className="apptools-split">
        <div className="apptools-list" role="listbox" aria-label="Commands and panels" tabIndex={0} onKeyDown={onKey}>
          {entries?.length ? entries.map((e) => (
            <div key={entryKey(e)} role="option" aria-selected={entryKey(e) === selected}
              className={entryKey(e) === selected ? 'apptools-entry selected' : 'apptools-entry'}
              title={e.item.location ? `Double-click to open ${e.item.location.file}:${e.item.location.line}` : undefined}
              onClick={() => entryKey(e) !== selected && select(e)} onDoubleClick={() => open(e)}>
              <div className="apptools-name">
                <span className={`codicon codicon-${e.kind === 'command' ? 'play' : 'table'}`} aria-hidden />
                <b>{e.item.name}</b><span className="muted-inline">{e.kind === 'command' ? 'Command' : 'Panel'}</span>
              </div>
              {e.item.description && <div className="apptools-about muted">{e.item.description}</div>}
            </div>
          )) : (
            <div className="empty muted">
              <p>{empty}</p>
              {empty === NOTHING_REGISTERED && <p>{REGISTER_HINT}</p>}
            </div>
          )}
        </div>
        <div className="apptools-detail">
          {!entry ? <p className="empty muted">Select a command or a panel</p> : (
            <>
              <div className="apptools-head">
                <b>{entry.item.name}</b>
                {entry.item.description && <div className="muted">{entry.item.description}</div>}
              </div>
              {entry.kind === 'command' && (entry.item.args ?? []).length > 0 && (
                <form className="apptools-form" onSubmit={(ev) => { ev.preventDefault(); void act(entry, texts); }}>
                  {(entry.item.args ?? []).map((a) => (
                    <ArgField key={a.name} arg={a} text={texts[a.name] ?? ''} onChange={(t) => setTexts((x) => ({ ...x, [a.name]: t }))} />
                  ))}
                  <button type="submit" hidden />
                </form>
              )}
              <div className="apptools-actions">
                <button disabled={result?.busy} onClick={() => void act(entry, texts)}>{entry.kind === 'command' ? 'Run' : 'Read Again'}</button>
                {result?.status && <span className="muted" role="status">{result.status}</span>}
                {result?.error && <span className="apptools-error" role="alert">{result.error}</span>}
              </div>
              <div className="apptools-result">
                {result && !result.busy && !result.error && result.value === undefined && <p className="empty muted">{NOTHING_RETURNED}</p>}
                {result?.value !== undefined && (typeof result.value === 'object'
                  ? <Fields value={result.value} depth={2} />
                  : <pre className="network-raw">{String(result.value)}</pre>)}
                {!result && entry.kind === 'command' && <p className="empty muted">Run the command to see what it returns</p>}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
}

/** One argument: a checkbox for a boolean, a choice list, or a text field. */
function ArgField({ arg, text, onChange }: { arg: AppArgInfo; text: string; onChange(t: string): void }) {
  const id = `app-arg-${arg.name}`;
  const field = arg.type === 'boolean'
    ? <input id={id} type="checkbox" checked={text === 'true'} onChange={(e) => onChange(String(e.target.checked))} />
    : arg.choices?.length
      ? <select id={id} value={text} onChange={(e) => onChange(e.target.value)}>{arg.choices.map((c) => <option key={c}>{c}</option>)}</select>
      : <input id={id} type="text" value={text} inputMode={arg.type === 'number' ? 'decimal' : undefined} spellCheck={false} onChange={(e) => onChange(e.target.value)} />;
  return (
    <div className="apptools-arg" title={arg.description || undefined}>
      <label htmlFor={id}>{arg.name}:</label>
      {field}
      {arg.description && <span className="muted-inline">{arg.description}</span>}
    </div>
  );
}
