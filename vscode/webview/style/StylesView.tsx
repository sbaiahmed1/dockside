// The Styles tab: the elements on screen as a tree, and the selected element's style edited live on the device, its
// box model, and Write to Code (docs/vscode/inspect/styles.md; the plugin's StylePanel and BoxModelView).
import { useEffect, useMemo, useRef, useState } from 'react';
import type { BoxModel, Sides, Styles, TreeState } from '../../src/protocol/generated';
import type { PanelVisible } from '../../src/webview-messages';
import { on, onRaw, request, requestRaw } from '../bus';
import { TreeList } from '../components/ComponentsView';
import { ancestorsOf, filterTree, singleChain, visibleRows } from '../components/tree';
import { ToolbarButton } from '../Toolbar';
import { boxTooltip, contentSize, sideText, valueText } from './boxModel';

/** The daemon's name for this tab's watcher (the Components tab has its own). */
const OWNER = 'panel-styles';
const EMPTY = "Choose an element: in the tree, with Pick on Device, or by putting the editor's cursor in its JSX tag.";

interface WriteResult {
  message: string;
  written: boolean;
}

export function StylesView({ active }: { active: boolean }) {
  const [state, setState] = useState<TreeState>({ includeHost: false });
  const [query, setQuery] = useState('');
  const [open, setOpen] = useState<Set<number>>(new Set());
  const [target, setTarget] = useState<number>();
  const [styles, setStyles] = useState<Styles | null>();
  const [box, setBox] = useState<BoxModel>();
  const [note, setNote] = useState<string>();
  const [followStatus, setFollowStatus] = useState<string>();
  const [following, setFollowing] = useState(false);
  const [layoutOn, setLayoutOn] = useState(false);
  const [adding, setAdding] = useState(false);
  const [panelVisible, setPanelVisible] = useState(true);
  const first = useRef(true);
  const loadingFor = useRef<number | undefined>(undefined);

  const tree = state.tree;
  const roots = useMemo(() => filterTree(tree?.roots ?? [], query), [tree, query]);
  const rows = useMemo(() => visibleRows(roots, open, query.trim() !== ''), [roots, open, query]);
  const q = query.trim().toLowerCase();
  const firstMatch = q ? rows.find((r) => r.node.name.toLowerCase().includes(q) || !!r.node.key?.toLowerCase().includes(q))?.node.id : undefined;

  const load = (id: number | undefined) => {
    loadingFor.current = id;
    if (id === undefined) {
      setStyles(undefined);
      setBox(undefined);
      return;
    }
    request('style.get', { id }).then(async (r) => {
      if (loadingFor.current !== id) return;
      setStyles(r.styles ?? null);
      const b = r.styles ? await request('layout.boxModel', { id: r.styles.hostId }).catch(() => undefined) : undefined;
      if (loadingFor.current === id) setBox(b?.box ?? undefined);
    }, () => undefined);
  };
  const loadRef = useRef(load);
  loadRef.current = load;

  const targetChanged = (id: number | undefined, reason?: string) => {
    setTarget(id);
    setNote(id === undefined ? reason : undefined);
    setAdding(false);
    loadRef.current(id);
    if (id !== undefined) {
      const path = ancestorsOf(treeRef.current?.roots ?? [], id);
      if (path) setOpen((o) => new Set([...o, ...path]));
    }
  };
  const treeRef = useRef(tree);
  treeRef.current = tree;
  const targetRef = useRef(targetChanged);
  targetRef.current = targetChanged;

  const refreshFollowing = () => void requestRaw('view.following', {}).then((r) => setFollowing(!!(r as { on: boolean }).on), () => undefined);

  useEffect(() => {
    const offs = [
      on('components/tree', setState),
      on('style/target', (t) => targetRef.current(t.id ?? undefined, t.reason ?? undefined)),
      on('inspector/followStatus', (s) => setFollowStatus(s.text ?? undefined)),
      on('layout/overlay', (s) => setLayoutOn(s.on)),
      onRaw('view/visible', (e) => setPanelVisible((e as PanelVisible).visible)),
    ];
    request('components.getTree', {}).then(setState, () => undefined);
    request('style.getTarget', {}).then((t) => targetRef.current(t.id ?? undefined), () => undefined);
    request('layout.getState', {}).then((s) => setLayoutOn(s.on), () => undefined);
    refreshFollowing();
    return () => offs.forEach((off) => off());
  }, []);

  const watching = active && panelVisible;
  useEffect(() => {
    void request('components.watch', { owner: OWNER, on: watching }).catch(() => undefined);
  }, [watching]);
  useEffect(() => () => void request('components.watch', { owner: OWNER, on: false }).catch(() => undefined), []);

  // A first tree opens down to the first branch, and to the selection; each new tree reads the selection's style again.
  useEffect(() => {
    if (!tree) {
      first.current = true;
      return;
    }
    if (first.current && tree.roots.length) {
      first.current = false;
      const path = target !== undefined ? ancestorsOf(tree.roots, target) ?? [] : [];
      setOpen(new Set([...singleChain(tree.roots), ...path]));
    }
    if (target !== undefined) load(target);
  }, [tree]);

  const select = (id: number) => void request('components.select', { id }).catch(() => undefined);
  const openId = (id: number, onOff: boolean) => setOpen((o) => {
    const next = new Set(o);
    if (onOff) next.add(id);
    else next.delete(id);
    return next;
  });

  const onKey = (e: React.KeyboardEvent) => {
    const i = rows.findIndex((r) => r.node.id === target);
    const row = rows[i];
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      const next = rows[Math.max(0, Math.min(rows.length - 1, i + (e.key === 'ArrowDown' ? 1 : -1)))];
      if (next) select(next.node.id);
    } else if (e.key === 'ArrowRight' && row?.children.length) {
      if (!row.open) openId(row.node.id, true);
      else select(row.children[0].id);
    } else if (e.key === 'ArrowLeft' && row) {
      if (row.open) openId(row.node.id, false);
      else {
        const parent = rows.slice(0, i).reverse().find((r) => r.depth < row.depth);
        if (parent) select(parent.node.id);
      }
    } else return;
    e.preventDefault();
  };

  const set = async (prop: string, value: string | null) => {
    if (!styles) return;
    const r = await request('style.set', { id: styles.hostId, prop, value: value ?? undefined }).catch(() => ({ applied: false }));
    if (!r.applied) setNote(`The app did not take ${prop}${value === null ? '' : `: ${value}`}.`);
    else setNote(undefined);
    load(target);
  };
  const reset = async () => {
    if (!styles) return;
    await request('style.reset', { id: styles.hostId }).catch(() => undefined);
    setNote(undefined);
    load(target);
  };
  const writeToCode = async () => {
    if (!styles) return;
    if (!styles.location) {
      setNote('The code that creates this element is not in the project.');
      return;
    }
    const r = await requestRaw('view.writeStyle', { location: styles.location, overrides: styles.overrides ?? {} })
      .catch((e) => ({ message: `Could not write the style: ${String(e?.message ?? e)}`, written: false })) as WriteResult;
    setNote(r.message);
  };
  const toggleLayout = () => void request('layout.setEnabled', { on: !layoutOn }).then((s) => setLayoutOn(s.on), () => undefined);

  const overrides = styles?.overrides ?? {};
  const changed = Object.keys(overrides);
  const merged = { ...(styles?.style ?? {}), ...overrides };
  const props = Object.keys(merged).sort();

  return (
    <div className="components styles">
      <div className="logs-toolbar">
        <ToolbarButton icon="inspect" title="Pick on Device" onClick={() => void request('inspector.setMode', { on: true }).catch(() => undefined)} />
        <ToolbarButton icon="target" title="Follow Editor Cursor" checked={following}
          onClick={() => { void requestRaw('view.toggleFollow', {}).then(refreshFollowing, () => undefined); }} />
        <ToolbarButton icon="refresh" title="Refresh Elements" onClick={() => void request('components.refresh', {})} />
        <ToolbarButton icon="layout" title="Layout Overlay" checked={layoutOn} onClick={toggleLayout} />
        <span className="toolbar-separator" />
        <ToolbarButton icon="add" title="Add Property" disabled={!styles} onClick={() => setAdding(true)} />
        <ToolbarButton icon="discard" title="Reset" disabled={!changed.length} onClick={() => void reset()} />
        <ToolbarButton icon="save" title="Write to Code" disabled={!changed.length} onClick={() => void writeToCode()} />
        <input className="logs-filter" type="search" placeholder="Search elements" aria-label="Search elements" value={query}
          onChange={(e) => setQuery(e.target.value)} />
      </div>
      <div className="components-split">
        <TreeList rows={rows} selected={target} onKey={onKey} onSelect={select} onToggle={openId} label="Elements"
          onOpen={select} empty={!tree ? 'Run the app to see its elements.' : query.trim() ? 'No element matches.' : 'No elements found.'}
          truncated={!!tree?.truncated} target={firstMatch ?? target} />
        <div className="component-details style-details">
          <div className="component-title">
            {styles
              ? <><b>{styles.owner ?? styles.element}</b> · {styles.element}{changed.length ? <span className="muted-inline"> · changed on the device: {changed.join(', ')}</span> : null}</>
              : target !== undefined && styles === null ? 'That element is gone (the screen changed). Pick it again.'
                : target === undefined ? (note ?? EMPTY) : null}
          </div>
          {followStatus && <div className="muted style-follow">{followStatus}</div>}
          {styles && note && <div className="style-note" role="status">{note}</div>}
          {box && <BoxModelDiagram box={box} />}
          {styles && (
            <table className="style-table">
              <thead><tr><th>Property</th><th>Value</th></tr></thead>
              <tbody>
                {props.length === 0 && !adding && <tr><td colSpan={2} className="muted">No style</td></tr>}
                {props.map((p) => (
                  <StyleRow key={`${styles.hostId}:${p}`} prop={p} value={valueText(merged[p])} changed={p in overrides} onSet={(v) => void set(p, v)} />
                ))}
                {adding && <AddRow onAdd={(p, v) => { setAdding(false); void set(p, v); }} onCancel={() => setAdding(false)} />}
              </tbody>
            </table>
          )}
        </div>
      </div>
    </div>
  );
}

/** One property: double-click or Enter edits the value; an empty value puts back the app's own. */
function StyleRow({ prop, value, changed, onSet }: { prop: string; value: string; changed: boolean; onSet(value: string | null): void }) {
  const [editing, setEditing] = useState(false);
  const [text, setText] = useState(value);
  const start = () => {
    setText(value);
    setEditing(true);
  };
  return (
    <tr className={changed ? 'changed' : undefined}>
      <td>{prop}</td>
      <td tabIndex={0} title="Double-click to change it on the device" onDoubleClick={start}
        onKeyDown={(e) => { if (e.key === 'Enter' && !editing) { e.preventDefault(); start(); } }}>
        {editing
          ? <input className="value-editor" autoFocus value={text} aria-label={`Value of ${prop}`} onChange={(e) => setText(e.target.value)}
            onBlur={() => setEditing(false)}
            onKeyDown={(e) => {
              if (e.key === 'Escape') setEditing(false);
              else if (e.key === 'Enter') {
                setEditing(false);
                if (text.trim() !== value) onSet(text.trim() === '' ? null : text.trim());
              }
            }} />
          : value}
      </td>
    </tr>
  );
}

/** Add Property: the name, then the value (the plugin's two dialogs, in the table). */
function AddRow({ onAdd, onCancel }: { onAdd(prop: string, value: string): void; onCancel(): void }) {
  const [prop, setProp] = useState('');
  const [value, setValue] = useState('');
  const valueInput = useRef<HTMLInputElement>(null);
  const key = (e: React.KeyboardEvent) => {
    if (e.key === 'Escape') onCancel();
  };
  return (
    <tr className="changed">
      <td><input className="value-editor" autoFocus placeholder="padding" aria-label="Property" value={prop} onChange={(e) => setProp(e.target.value)}
        onKeyDown={(e) => { key(e); if (e.key === 'Enter' && prop.trim()) valueInput.current?.focus(); }} /></td>
      <td><input ref={valueInput} className="value-editor" placeholder="24" aria-label="Value" value={value} onChange={(e) => setValue(e.target.value)}
        onKeyDown={(e) => { key(e); if (e.key === 'Enter' && prop.trim() && value.trim()) onAdd(prop.trim(), value.trim()); }} /></td>
    </tr>
  );
}

/** Margin, border, padding and the content's size, as browsers' developer tools draw them. */
function BoxModelDiagram({ box }: { box: BoxModel }) {
  const layer = (name: string, sides: Sides, inner: React.ReactNode) => (
    <div className={`box-layer box-${name}`}>
      <span className="box-name">{name}</span>
      <span className="box-top">{sideText(sides.top)}</span>
      <div className="box-middle">
        <span className="box-side">{sideText(sides.left)}</span>
        {inner}
        <span className="box-side">{sideText(sides.right)}</span>
      </div>
      <span className="box-bottom">{sideText(sides.bottom)}</span>
    </div>
  );
  return (
    <div className="box-model" title={boxTooltip(box)} aria-label={`Box model: ${boxTooltip(box).replace(/\n/g, ', ')}`}>
      {layer('margin', box.margin, layer('border', box.border, layer('padding', box.padding, <div className="box-content">{contentSize(box)}</div>)))}
    </div>
  );
}
