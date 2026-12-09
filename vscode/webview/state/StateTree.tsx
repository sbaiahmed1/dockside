// A JSON value as the State tab's folding tree (src/state/json.ts has the rules). The unfolded paths are the caller's,
// so they are kept from one state to the next. A right-click gives Copy Value / Copy Path.
import { useEffect, useRef } from 'react';
import { pathText, pretty, valueText, visibleRows, type Row } from '../../src/state/json';
import { Icon } from '../Toolbar';

export function StateTree(props: {
  value: unknown;
  open: ReadonlySet<string>;
  onOpen(open: Set<string>): void;
  selected?: string;
  onSelect(id: string): void;
  label: string;
}) {
  const { value, open, onOpen, selected, onSelect } = props;
  const rows = visibleRows(value, open);
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!selected) return;
    ref.current?.querySelector('.json-row.selected')?.scrollIntoView({ block: 'nearest' });
  }, [selected]);

  const toggle = (row: Row, to = !row.open) => {
    if (!row.container) return;
    const next = new Set(open);
    if (to) next.add(row.id);
    // What was unfolded under it stays so, for when it is unfolded again.
    else next.delete(row.id);
    onOpen(next);
  };

  const onKey = (e: React.KeyboardEvent) => {
    const i = rows.findIndex((r) => r.id === selected);
    const row = rows[i];
    if (e.key === 'ArrowDown') onSelect(rows[Math.min(rows.length - 1, i + 1)]?.id ?? rows[0]?.id);
    else if (e.key === 'ArrowUp') onSelect(rows[Math.max(0, i - 1)]?.id ?? rows[0]?.id);
    else if (e.key === 'ArrowRight' && row) toggle(row, true);
    else if (e.key === 'ArrowLeft' && row) toggle(row, false);
    else return;
    e.preventDefault();
  };

  return (
    <div className="json-tree state-tree" role="tree" aria-label={props.label} tabIndex={0} ref={ref} onKeyDown={onKey}>
      {rows.map((row) => {
        const v = valueText(row.value, row.open);
        const context = JSON.stringify({
          webviewSection: 'stateValue',
          preventDefaultContextMenuItems: true,
          value: pretty(row.value),
          ...(row.path ? { path: pathText(row.path) } : {}),
        });
        return (
          <div
            key={row.id}
            role="treeitem"
            aria-level={row.depth + 1}
            aria-expanded={row.container ? row.open : undefined}
            aria-selected={row.id === selected}
            className={row.id === selected ? 'json-row selected' : 'json-row'}
            style={{ paddingLeft: row.depth * 14 }}
            data-vscode-context={context}
            onClick={() => {
              onSelect(row.id);
              toggle(row);
            }}
            onContextMenu={() => onSelect(row.id)}
          >
            {row.container ? <Icon name={row.open ? 'chevron-down' : 'chevron-right'} /> : <span className="json-spacer" />}
            {row.key !== null && (typeof row.key === 'number'
              ? <span className="json-colon">{row.key}:</span>
              : <><span className="json-key">{row.key}</span><span className="json-colon">:</span></>)}
            <span className={v.cls}>{v.text}</span>
            {v.json && <span className="json-marker">JSON string</span>}
          </div>
        );
      })}
    </div>
  );
}
