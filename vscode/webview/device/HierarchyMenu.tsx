// The right-click menu of Inspect Element: every component under the point, each opening its own source (the
// plugin's showHierarchy popup).
import { useEffect, useRef } from 'react';
import type { InspectResult } from '../../src/protocol/generated';
import { request } from '../bus';
import { hierarchyRows } from './inspect';

interface Props {
  x: number;
  y: number;
  result: InspectResult;
  onClose(): void;
  onNote(text: string | undefined): void;
}

export function HierarchyMenu({ x, y, result, onClose, onNote }: Props) {
  const root = useRef<HTMLDivElement>(null);
  const rows = hierarchyRows(result);

  useEffect(() => {
    root.current?.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus();
    const key = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose(); };
    const click = (e: MouseEvent) => { if (!root.current?.contains(e.target as Node)) onClose(); };
    document.addEventListener('keydown', key);
    document.addEventListener('mousedown', click);
    return () => {
      document.removeEventListener('keydown', key);
      document.removeEventListener('mousedown', click);
    };
  }, [onClose]);

  // Kept inside the window: the menu opens at the pointer, which can be near an edge.
  const style = { left: Math.min(x, window.innerWidth - 260), top: Math.min(y, Math.max(0, window.innerHeight - 28 * rows.length - 40)) };
  return (
    <div className="hierarchy-menu" role="menu" aria-label="Components" style={style} ref={root}>
      <div className="hierarchy-title">Components</div>
      {rows.map((row, i) => (
        <button key={i} role="menuitem" disabled={!row.where} className={row.host ? 'host' : row.primary ? 'primary' : undefined}
          title={row.item.location ? `${row.item.location.file}:${row.item.location.line}` : 'No source location'}
          onClick={async () => {
            onClose();
            const { opened } = await request('inspector.open', { name: row.item.name, location: row.item.location! }).catch(() => ({ opened: false }));
            onNote(opened ? undefined : `Could not open the source of ${row.item.name}.`);
          }}>
          <span>{row.item.name}</span>
          {row.where && <span className="muted-inline">{row.where}</span>}
        </button>
      ))}
    </div>
  );
}
