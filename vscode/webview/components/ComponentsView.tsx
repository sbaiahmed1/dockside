// The Components tab: the app's React tree, live while the tab shows, and the selected component's props, hooks and
// state, which can be edited (docs/vscode/inspect/components-tree.md; the plugin's ComponentsPanel).
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { ComponentDetailsResult, EditKind, TreeState, Value } from '../../src/protocol/generated';
import type { PanelVisible } from '../../src/webview-messages';
import { on, onRaw, pageState, request, requestRaw, savePageState } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';
import { ancestorsOf, fileName, filterTree, initialText, parentIds, parseInput, rootIds, singleChain, visibleRows } from './tree';

const ROW = 22;
/** The webview's name for the daemon's watchers: one page, one watcher. */
const OWNER = 'panel';

export function ComponentsView({ active }: { active: boolean }) {
  const [state, setState] = useState<TreeState>({ includeHost: false });
  const [includeHost, setIncludeHost] = useState(() => pageState().componentsHost ?? false);
  const [query, setQuery] = useState('');
  const [open, setOpen] = useState<Set<number>>(new Set());
  const [selected, setSelected] = useState<number>();
  const [details, setDetails] = useState<ComponentDetailsResult | null>();
  const [panelVisible, setPanelVisible] = useState(true);
  const first = useRef(true);
  const detailsFor = useRef<number | undefined>(undefined);

  const tree = state.tree;
  const roots = useMemo(() => filterTree(tree?.roots ?? [], query), [tree, query]);
  const rows = useMemo(() => visibleRows(roots, open, query.trim() !== ''), [roots, open, query]);
  // While searching, the list goes to the first match: in a deep tree it is far down and to the right.
  const q = query.trim().toLowerCase();
  const firstMatch = q ? rows.find((r) => r.node.name.toLowerCase().includes(q) || !!r.node.key?.toLowerCase().includes(q))?.node.id : undefined;

  const loadDetails = (id: number) => {
    detailsFor.current = id;
    request('components.details', { id }).then((r) => {
      if (detailsFor.current === id) setDetails(r.details ?? null);
    }, () => undefined);
  };

  /** [highlight]: a choice in the tree, outlined on the device and shown in Styles; not when the device chose it. */
  const select = (id: number, highlight: boolean) => {
    setSelected(id);
    const path = ancestorsOf(tree?.roots ?? [], id);
    if (path) setOpen((o) => new Set([...o, ...path]));
    if (highlight) void request('components.select', { id }).catch(() => undefined);
    loadDetails(id);
  };
  const selectRef = useRef(select);
  selectRef.current = select;

  useEffect(() => {
    const offs = [
      on('components/tree', setState),
      on('components/reveal', (r) => selectRef.current(r.id, false)),
      onRaw('view/visible', (e) => setPanelVisible((e as PanelVisible).visible)),
    ];
    request('components.getTree', {}).then(setState, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);

  useEffect(() => {
    savePageState({ componentsHost: includeHost });
    void request('components.setIncludeHost', { on: includeHost }).catch(() => undefined);
  }, [includeHost]);

  // Follow the app's renders only while the tab is on screen.
  const watching = active && panelVisible;
  useEffect(() => {
    void request('components.watch', { owner: OWNER, on: watching }).catch(() => undefined);
  }, [watching]);
  useEffect(() => () => void request('components.watch', { owner: OWNER, on: false }).catch(() => undefined), []);

  // A first tree opens down to the first branch; later ones keep what is open. The selection's values follow too.
  useEffect(() => {
    if (!tree) {
      first.current = true;
      setDetails(undefined);
      return;
    }
    if (first.current && tree.roots.length) {
      first.current = false;
      setOpen(singleChain(tree.roots));
    }
    if (selected !== undefined) {
      if (ancestorsOf(tree.roots, selected)) loadDetails(selected);
      else setDetails(null);
    }
  }, [tree]);

  const openId = (id: number, on: boolean) => setOpen((o) => {
    const next = new Set(o);
    if (on) next.add(id);
    else next.delete(id);
    return next;
  });

  const onKey = (e: React.KeyboardEvent) => {
    const i = rows.findIndex((r) => r.node.id === selected);
    const row = rows[i];
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      const next = rows[Math.max(0, Math.min(rows.length - 1, i + (e.key === 'ArrowDown' ? 1 : -1)))];
      if (next) select(next.node.id, true);
    } else if (e.key === 'ArrowRight' && row?.children.length) {
      if (!row.open) openId(row.node.id, true);
      else select(row.children[0].id, true);
    } else if (e.key === 'ArrowLeft' && row) {
      if (row.open) openId(row.node.id, false);
      else {
        const parent = rows.slice(0, i).reverse().find((r) => r.depth < row.depth);
        if (parent) select(parent.node.id, true);
      }
    } else if (e.key === 'Enter' && selected !== undefined) {
      void request('components.open', { id: selected, usage: false });
    } else return;
    e.preventDefault();
  };

  return (
    <div className="components">
      <div className="logs-toolbar">
        <ToolbarButton icon="refresh" title="Refresh" onClick={() => void request('components.refresh', {})} />
        <ToolbarButton icon="symbol-misc" title="Show Host Views" checked={includeHost} onClick={() => setIncludeHost((h) => !h)} />
        <ToolbarButton icon="expand-all" title="Expand All" onClick={() => setOpen(parentIds(tree?.roots ?? []))} />
        <ToolbarButton icon="collapse-all" title="Collapse All" onClick={() => setOpen(rootIds(tree?.roots ?? []))} />
        <input className="logs-filter" type="search" placeholder="Search components" aria-label="Search components" value={query}
          onChange={(e) => setQuery(e.target.value)} />
      </div>
      <div className="components-split">
        <TreeList rows={rows} selected={selected} onKey={onKey} onSelect={(id) => select(id, true)} onToggle={openId}
          onOpen={(id) => void request('components.open', { id, usage: false })}
          empty={!tree ? 'Run the app to see its components.' : query.trim() ? 'No component matches.' : 'No components found.'}
          truncated={!!tree?.truncated} target={firstMatch ?? selected} />
        <Details details={details} onOwner={(id) => {
          if (!ancestorsOf(roots, id)) setQuery('');
          select(id, true);
        }} onEdited={() => selected !== undefined && setTimeout(() => loadDetails(selected), 250)} />
      </div>
    </div>
  );
}

/** The virtualized component tree, also the Styles tab's element tree. */
export function TreeList(props: {
  rows: ReturnType<typeof visibleRows>;
  /** For screen readers: `Components`, `Elements`. */
  label?: string;
  selected?: number;
  empty: string;
  truncated: boolean;
  /** The row to bring into view: the selection, or the first match while searching. */
  target?: number;
  onKey(e: React.KeyboardEvent): void;
  onSelect(id: number): void;
  onToggle(id: number, open: boolean): void;
  onOpen(id: number): void;
}) {
  const box = useRef<HTMLDivElement>(null);
  const [scroll, setScroll] = useState(0);
  const [height, setHeight] = useState(400);
  useEffect(() => {
    const el = box.current;
    if (!el) return;
    const observer = new ResizeObserver(() => setHeight(el.clientHeight));
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  // The target row comes into view, also when the device or the editor chose it, across as well as down.
  const index = props.rows.findIndex((r) => r.node.id === props.target);
  useLayoutEffect(() => {
    const el = box.current;
    if (!el || index < 0) return;
    const top = index * ROW;
    if (top < el.scrollTop) el.scrollTop = top;
    else if (top + ROW > el.scrollTop + el.clientHeight) el.scrollTop = top + ROW - el.clientHeight;
    const left = indent(props.rows[index].depth);
    if (left < el.scrollLeft || left > el.scrollLeft + el.clientWidth - 120) el.scrollLeft = Math.max(0, left - 24);
  }, [index, props.target]);

  const from = Math.max(0, Math.floor(scroll / ROW) - 10);
  const to = Math.min(props.rows.length, Math.ceil((scroll + height) / ROW) + 10);
  return (
    <div ref={box} className="component-list" role="tree" aria-label={props.label ?? 'Components'} tabIndex={0} onKeyDown={props.onKey}
      onScroll={(e) => setScroll(e.currentTarget.scrollTop)}>
      {props.rows.length === 0 && <p className="muted">{props.empty}</p>}
      <div style={{ height: props.rows.length * ROW, width: width(props.rows), position: 'relative', minWidth: '100%' }}>
        {props.rows.slice(from, to).map((r, i) => (
          <div key={r.node.id} role="treeitem" aria-selected={r.node.id === props.selected} aria-expanded={r.children.length ? r.open : undefined}
            className={r.node.id === props.selected ? 'component-row selected' : 'component-row'}
            style={{ top: (from + i) * ROW, paddingLeft: indent(r.depth) }}
            onClick={() => props.onSelect(r.node.id)} onDoubleClick={() => props.onOpen(r.node.id)}>
            {r.children.length
              ? <span className="twisty" onClick={(e) => { e.stopPropagation(); props.onToggle(r.node.id, !r.open); }}><Icon name={r.open ? 'chevron-down' : 'chevron-right'} /></span>
              : <span className="twisty" />}
            <span className={r.node.host ? 'component-name host' : 'component-name'}>{r.node.name}</span>
            {r.node.key && <span className="muted-inline">key="{r.node.key}"</span>}
          </div>
        ))}
      </div>
      {props.truncated && <p className="muted">Only the first 5000 components are shown.</p>}
    </div>
  );
}

const indent = (depth: number) => 4 + depth * 12;

/** Wide enough for the deepest row shown: the list scrolls across rather than cutting names. */
function width(rows: ReturnType<typeof visibleRows>): number {
  let max = 0;
  for (const r of rows) max = Math.max(max, indent(r.depth) + 24 + r.node.name.length * 7.5 + (r.node.key ? r.node.key.length * 7.5 + 50 : 0));
  return max;
}

interface Section {
  title: string;
  kind: EditKind;
  items: { item: Value; index?: number }[];
}

function Details({ details, onOwner, onEdited }: { details?: ComponentDetailsResult | null; onOwner(id: number): void; onEdited(): void }) {
  // Values opened by the developer stay open when the details reload, by their names from the section down.
  const [opened, setOpened] = useState<Set<string>>(new Set());
  if (!details) return <div className="component-details"><p className="muted">{details === null ? 'The component is no longer mounted.' : 'Select a component.'}</p></div>;
  const sections: Section[] = [{ title: 'Props', kind: 'prop', items: (details.props ?? []).map((item) => ({ item })) }];
  if (details.hooks?.length) {
    sections.push({ title: 'Hooks', kind: 'hook', items: details.hooks.map((h) => ({ item: { ...h.value, name: `${h.index + 1}. ${h.kind}` }, index: h.index })) });
  }
  if (details.state) sections.push({ title: 'State', kind: 'classState', items: details.state.map((item) => ({ item })) });
  const toggle = (key: string) => setOpened((o) => {
    const next = new Set(o);
    if (!next.delete(key)) next.add(key);
    return next;
  });
  const closed = (key: string) => opened.has(`-${key}`);
  return (
    <div className="component-details">
      <div className="component-title">
        <b>{details.name}</b>
        {details.key && <span className="muted-inline"> key="{details.key}"</span>}
      </div>
      <div className="component-links">
        {details.definition && (
          <a href="#" onClick={(e) => { e.preventDefault(); void request('components.open', { id: details.id, usage: false }); }}>
            Defined in {fileName(details.definition.file)}:{details.definition.line}
          </a>
        )}
        {details.usage && (
          <a href="#" onClick={(e) => { e.preventDefault(); void request('components.open', { id: details.id, usage: true }); }}>
            Used in {fileName(details.usage.file)}:{details.usage.line}
          </a>
        )}
      </div>
      {!!details.owners?.length && (
        <div className="component-links">
          <span className="muted-inline">Rendered by</span>
          {details.owners.slice(0, 6).map((o) => (
            <a key={o.id} href="#" onClick={(e) => { e.preventDefault(); onOwner(o.id); }}>{o.name}</a>
          ))}
        </div>
      )}
      <div className="json-tree" role="tree">
        {sections.map((s) => (
          <div key={s.title} role="treeitem" aria-expanded={!closed(s.title)}>
            <div className="json-row section" onClick={() => toggle(`-${s.title}`)}>
              <Icon name={closed(s.title) ? 'chevron-right' : 'chevron-down'} />
              <span className="json-key">{s.title}</span>
            </div>
            {!closed(s.title) && (s.items.length === 0
              ? <div className="json-row muted-inline" style={{ paddingLeft: 30 }}>(none)</div>
              : s.items.map(({ item, index }) => (
                <ValueRow key={item.name} item={item} depth={1} parent={s.title} opened={opened} toggle={toggle}
                  edit={(target, value) => request('components.edit', { id: details.id, kind: s.kind, index, path: target.path ?? [], value })}
                  onEdited={onEdited} />
              )))}
          </div>
        ))}
      </div>
    </div>
  );
}

function ValueRow(props: {
  item: Value;
  depth: number;
  parent: string;
  opened: Set<string>;
  toggle(key: string): void;
  edit(target: Value, value: unknown): Promise<{ applied: boolean }>;
  onEdited(): void;
}) {
  const { item, depth } = props;
  const key = `${props.parent}/${item.name}`;
  const container = item.children !== undefined && item.children !== null;
  const isOpen = container && props.opened.has(key);
  const [editing, setEditing] = useState<string>();
  const [invalid, setInvalid] = useState(false);
  const canEdit = !!item.editable && !container;

  const apply = async () => {
    const parsed = parseInput(editing ?? '', item.kind);
    if (!parsed) {
      setInvalid(true);
      return;
    }
    setEditing(undefined);
    const { applied } = await props.edit(item, parsed.value).catch(() => ({ applied: false }));
    if (applied) props.onEdited();
    else void requestRaw('view.warn', { message: `Could not change ${item.name}: the component is no longer mounted.` });
  };

  return (
    <div role="treeitem" aria-expanded={container ? isOpen : undefined}>
      <div className="json-row" style={{ paddingLeft: depth * 14 }} tabIndex={canEdit ? 0 : undefined}
        title={canEdit ? 'Double-click or press Enter to edit' : undefined}
        onClick={() => container && props.toggle(key)}
        onDoubleClick={() => canEdit && setEditing(initialText(item))}
        onKeyDown={(e) => { if (e.key === 'Enter' && canEdit && editing === undefined) setEditing(initialText(item)); }}>
        {container ? <Icon name={isOpen ? 'chevron-down' : 'chevron-right'} /> : <span className="json-spacer" />}
        <span className="json-key">{item.name}</span>
        <span className="json-colon">:</span>
        {editing !== undefined
          ? <input className={invalid ? 'value-editor invalid' : 'value-editor'} autoFocus value={editing}
              aria-label={`New value of ${item.name}`} title="Enter to apply · JSON or text"
              onChange={(e) => { setEditing(e.target.value); setInvalid(false); }}
              onBlur={() => setEditing(undefined)}
              onKeyDown={(e) => {
                e.stopPropagation();
                if (e.key === 'Enter') void apply();
                if (e.key === 'Escape') setEditing(undefined);
              }} />
          : <span className={`json-${kindClass(item.kind)}`}>{item.preview}</span>}
      </div>
      {isOpen && item.children!.map((c) => (
        <ValueRow key={c.name} {...props} item={c} depth={depth + 1} parent={key} />
      ))}
    </div>
  );
}

function kindClass(kind: string): string {
  if (kind === 'string') return 'string';
  if (kind === 'number') return 'number';
  if (kind === 'boolean') return 'boolean';
  if (kind === 'null' || kind === 'undefined') return 'null';
  return 'summary';
}
