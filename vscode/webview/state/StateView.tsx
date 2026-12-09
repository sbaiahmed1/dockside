// The State tab (docs/vscode/understand/state.md; the plugin's StatePanel): the app's Redux, Zustand, Jotai and React
// Query state. A store picker, the store's action log (newest first, filtered), and for the entry chosen what changed
// (Diff), what the action carried (Action) and the state after it (State). Following the app refreshes every 2 s
// while the tab is shown. Time travel and React Query's refetch go through the palette commands (StateControl).
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { StateEntryInfo, StateSourceInfo } from '../../src/protocol/generated';
import {
  changeParts, changesText, clockText, isQuiet, JUMP_HELP, JUMP_KINDS, labelParts, noChangesText, sameHistory, shownEntries, storeTitle,
} from '../../src/state/entries';
import { allOpen, decodeNested, initialOpen, parse, pathId, reveal, type Key } from '../../src/state/json';
import { command, onRaw, request, requestRaw } from '../bus';
import { ToolbarButton } from '../Toolbar';
import { StateTree } from './StateTree';

type Tab = 'diff' | 'action' | 'state';
const TABS: [Tab, string][] = [['diff', 'Diff'], ['action', 'Action'], ['state', 'State']];
const FOLLOW_MS = 2000;

const warn = (message: string) => void requestRaw('view.warn', { message });

/** Time travel is offered for this store (a Redux store only when it was made through Dockside's hook). */
const canJump = (s: StateSourceInfo) => JUMP_KINDS.includes(s.kind) && s.canJump;

export function StateView({ active }: { active: boolean }) {
  const [sources, setSources] = useState<StateSourceInfo[] | undefined>();
  const [storeId, setStoreId] = useState<string | undefined>();
  const [filter, setFilter] = useState('');
  const [seq, setSeq] = useState<number | undefined>();
  const [tab, setTab] = useState<Tab>('state');
  const [status, setStatus] = useState<string | undefined>();
  const [following, setFollowing] = useState(true);
  const [panelVisible, setPanelVisible] = useState(true);
  const [change, setChange] = useState<number | undefined>();
  const [revealTick, setRevealTick] = useState(0);

  // The state shown, decoded, with its unfolded paths kept while the store stays the same.
  const [stateValue, setStateValue] = useState<unknown>(undefined);
  const [stateOpen, setStateOpen] = useState<Set<string>>(new Set());
  const [stateRow, setStateRow] = useState<string | undefined>();
  const [actionOpen, setActionOpen] = useState<Set<string>>(new Set());
  const [actionRow, setActionRow] = useState<string | undefined>();
  const shown = useRef<{ storeId?: string; key?: string; token: number }>({ token: 0 });
  const pendingReveal = useRef<Key[] | undefined>(undefined);

  const source = sources?.find((s) => s.id === storeId);
  const entries = useMemo(() => (source ? shownEntries(source.history, filter) : []), [source, filter]);
  const entry = source?.history.find((e) => e.seq === seq);
  const payload = useMemo(() => (entry?.payload === undefined ? undefined : decodeNested(entry.payload)), [entry]);

  const refresh = useCallback(async (quiet: boolean) => {
    const r = await request('state.list', {}).catch((e: Error) => ({ sources: undefined, error: e.message }));
    if (!r.sources) {
      if (!quiet) setStatus(r.error ?? 'The app is not connected.');
      return;
    }
    const found = r.sources;
    setStatus(found.length ? undefined : 'No stores found among the app\'s module exports and providers.');
    setSources((old) => {
      // Unchanged logs keep the same objects, so nothing is drawn again.
      if (old && old.length === found.length && found.every((s, i) => s.id === old[i].id && s.state === old[i].state && sameHistory(old[i].history, s.history))) return old;
      return found;
    });
    setStoreId((id) => (id && found.some((s) => s.id === id) ? id : found[0]?.id));
  }, []);

  useEffect(() => {
    void requestRaw('view.stateFollowing', {}).then((r) => setFollowing((r as { on: boolean }).on), () => undefined);
    return onRaw('view/visible', (e) => setPanelVisible((e as { visible: boolean }).visible));
  }, []);

  // Found once the tab is first opened; then followed while shown.
  const opened = useRef(false);
  useEffect(() => {
    if (!active || opened.current) return;
    opened.current = true;
    void refresh(true);
  }, [active, refresh]);
  useEffect(() => {
    if (!following || !active || !panelVisible || !sources?.length) return;
    const timer = setInterval(() => void refresh(true), FOLLOW_MS);
    return () => clearInterval(timer);
  }, [following, active, panelVisible, sources?.length, refresh]);

  // The entry chosen goes when its store changes or its entry leaves the log.
  useEffect(() => {
    if (seq !== undefined && !source?.history.some((e) => e.seq === seq)) setSeq(undefined);
  }, [source, seq]);

  // The state after the entry chosen (the latest: the store's own; an older one: asked of the app).
  useEffect(() => {
    if (!source) {
      setStateValue(undefined);
      shown.current = { token: shown.current.token + 1 };
      return;
    }
    const last = source.history[source.history.length - 1];
    const latest = !entry || entry.seq === last?.seq;
    const key = latest ? `latest:${source.state}` : `seq:${entry!.seq}`;
    if (shown.current.storeId === source.id && shown.current.key === key) {
      // Shown already: only the way to a change to unfold (Diff, double-click).
      const path = pendingReveal.current;
      pendingReveal.current = undefined;
      if (path) {
        const r = reveal(stateValueRef.current, path, stateOpenRef.current);
        setStateOpen(r.open);
        setStateRow(r.path.length ? pathId(r.path) : undefined);
      }
      return;
    }
    const token = ++shown.current.token;
    const show = (text: string | null | undefined) => {
      if (token !== shown.current.token) return;
      const value = decodeNested(parse(text));
      const sameStore = shown.current.storeId === source.id;
      let open = sameStore ? stateOpenRef.current : initialOpen(value);
      shown.current = { storeId: source.id, key, token };
      setStateValue(value);
      const path = pendingReveal.current;
      pendingReveal.current = undefined;
      if (path) {
        const r = reveal(value, path, open);
        open = r.open;
        setStateRow(r.path.length ? pathId(r.path) : undefined);
      } else if (!sameStore) setStateRow(undefined);
      setStateOpen(open);
    };
    if (latest) show(source.state);
    else void request('state.stateAt', { id: source.id, seq: entry!.seq }).then((r) => {
      if (r.error) setStatus(r.error);
      show(r.json ?? null);
    }, (e: Error) => setStatus(e.message));
  }, [source, entry, revealTick]);
  const stateOpenRef = useRef(stateOpen);
  stateOpenRef.current = stateOpen;
  const stateValueRef = useRef(stateValue);
  stateValueRef.current = stateValue;

  // A new entry: its action unfolded afresh, no change chosen.
  useEffect(() => {
    setActionOpen(initialOpen(payload, 1));
    setActionRow(undefined);
    setChange(undefined);
  }, [payload]);

  const showChange = (i: number) => {
    const c = entry?.changes[i];
    if (!c) return;
    pendingReveal.current = c.path.filter((k): k is Key => typeof k === 'string' || typeof k === 'number');
    setTab('state');
    setRevealTick((t) => t + 1);
  };

  // The palette's commands ask the tab for the store and entry chosen.
  const act = useRef<(action: string, on?: boolean) => void>(() => undefined);
  act.current = (action, on) => {
    switch (action) {
      case 'refresh':
        return void refresh(false);
      case 'follow':
        return setFollowing(!!on);
      case 'jump':
        if (!source || !entry) return warn('Choose an entry of the store\'s log first.');
        if (!canJump(source)) return warn(source.kind === 'redux' ? JUMP_HELP : 'Time travel is for Redux, Zustand and Jotai.');
        return command('dockside.jumpToState', { id: source.id, seq: entry.seq });
      case 'refetch':
      case 'invalidate':
        if (source?.kind !== 'react-query') return warn('Choose a React Query client first.');
        return command(action === 'refetch' ? 'dockside.refetchQuery' : 'dockside.invalidateQuery', { id: source.id });
      case 'expandAll':
      case 'collapseAll': {
        const all = action === 'expandAll';
        if (tab === 'state') setStateOpen(all ? allOpen(stateValue) : new Set());
        else if (tab === 'action') setActionOpen(all ? allOpen(payload) : new Set());
        return;
      }
    }
  };
  useEffect(() => onRaw('view/state', (p) => {
    const { action, on } = p as { action: string; on?: boolean };
    act.current(action, on);
  }), []);

  const isQuery = source?.kind === 'react-query';
  const jumpable = !!source && canJump(source);
  const note = status ?? (source?.kind === 'redux' && !source.canJump ? JUMP_HELP : undefined);

  return (
    <div className="state">
      <div className="toolbar">
        <ToolbarButton icon="refresh" title="Refresh" onClick={() => void refresh(false)} />
        <ToolbarButton icon="eye" title="Follow the App" checked={following} onClick={() => command('dockside.followState', !following)} />
        <ToolbarButton icon="history" title="Jump to This State" disabled={!jumpable || !entry} onClick={() => act.current('jump')} />
        {isQuery && <ToolbarButton icon="sync" title="Refetch Query…" onClick={() => act.current('refetch')} />}
        {isQuery && <ToolbarButton icon="circle-slash" title="Invalidate Query…" onClick={() => act.current('invalidate')} />}
        <span className="toolbar-separator" />
        <ToolbarButton icon="expand-all" title="Expand All" disabled={tab === 'diff'} onClick={() => act.current('expandAll')} />
        <ToolbarButton icon="collapse-all" title="Collapse All" disabled={tab === 'diff'} onClick={() => act.current('collapseAll')} />
      </div>
      <div className="state-pick">
        <select aria-label="Store" value={storeId ?? ''} disabled={!sources?.length} onChange={(e) => { setStoreId(e.target.value); setSeq(undefined); }}>
          {!sources?.length && <option value="">No stores</option>}
          {sources?.map((s) => <option key={s.id} value={s.id}>{storeTitle(s)}</option>)}
        </select>
        <input type="search" placeholder="Filter actions" aria-label="Filter actions" value={filter} onChange={(e) => setFilter(e.target.value)} />
      </div>
      {note && <p className="status muted" role="status">{note}</p>}
      <ul className="state-log" role="listbox" aria-label="Actions">
        {source && !entries.length && <li className="empty muted">{filter ? 'No actions match the filter' : 'No changes recorded yet'}</li>}
        {entries.map((e) => (
          <EntryRow key={e.seq} entry={e} storeId={source!.id} jumpable={jumpable} selected={e.seq === seq} onSelect={() => setSeq(e.seq === seq ? undefined : e.seq)} />
        ))}
      </ul>
      <div className="tab-row" role="tablist">
        {TABS.map(([t, title]) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>{title}</button>
        ))}
      </div>
      <div role="tabpanel" className="state-panel">
        {tab === 'diff' && (
          entry?.changes.length
            ? (
              <ul className="state-changes" aria-label="Changes">
                {entry.changes.map((c, i) => {
                  const p = changeParts(c);
                  return (
                    <li key={i} className={i === change ? 'selected' : undefined} title="Double-click to show it in the state"
                      onClick={() => setChange(i)} onDoubleClick={() => showChange(i)}>
                      <span className="json-key">{c.pathText}</span>
                      {p.word && <span className="muted-inline state-gap">{p.word}</span>}
                      {p.before !== undefined && <span className="state-before state-gap">{p.before}</span>}
                      {p.before !== undefined && p.after !== undefined && <span className="muted-inline state-gap">→</span>}
                      {p.after !== undefined && <span className="state-after state-gap">{p.after}</span>}
                    </li>
                  );
                })}
                {entry.changeCount > entry.changes.length && <li className="muted">… {changesText(entry.changeCount - entry.changes.length)} more</li>}
              </ul>
            )
            : <p className="empty muted">{noChangesText(entry)}</p>
        )}
        {tab === 'action' && (
          !entry ? <p className="empty muted">Choose an entry of the log</p>
            : payload === undefined ? <p className="empty muted">This action carries nothing besides its type</p>
              : <StateTree value={payload} open={actionOpen} onOpen={setActionOpen} selected={actionRow} onSelect={setActionRow} label="Action" />
        )}
        {tab === 'state' && (
          !source ? <p className="empty muted">Refresh to find Redux, Zustand, Jotai and React Query state</p>
            : <StateTree value={stateValue} open={stateOpen} onOpen={setStateOpen} selected={stateRow} onSelect={setStateRow} label="State" />
        )}
      </div>
    </div>
  );
}

function EntryRow(props: { entry: StateEntryInfo; storeId: string; jumpable: boolean; selected: boolean; onSelect(): void }) {
  const { entry: e } = props;
  const { prefix, name } = labelParts(e);
  const context = JSON.stringify({ webviewSection: 'stateEntry', preventDefaultContextMenuItems: true, id: props.storeId, seq: e.seq, canJump: props.jumpable });
  return (
    <li role="option" aria-selected={props.selected} className={['state-entry', props.selected ? 'selected' : '', isQuiet(e) ? 'quiet' : ''].filter(Boolean).join(' ')}
      data-vscode-context={context} onClick={props.onSelect}>
      <span className="state-label"><span className="state-prefix">{prefix}</span>{name}</span>
      <span className="state-meta">{e.changeCount ? changesText(e.changeCount) : ''}</span>
      <span className="state-meta">{clockText(e.time)}</span>
    </li>
  );
}
