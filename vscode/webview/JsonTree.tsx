// A JSON value as a tree that folds, like the plugin's JsonTree: objects and arrays open to [unfoldDepth], keys and
// values in the editor's colours. With [plainStrings], strings show without quotes (headers).
import { useState } from 'react';
import { Icon } from './Toolbar';

export function JsonTree({ value, unfoldDepth = 2, plainStrings = false }: { value: unknown; unfoldDepth?: number; plainStrings?: boolean }) {
  return (
    <div className="json-tree" role="tree">
      {isContainer(value)
        ? entries(value).map(([k, v]) => <Node key={k} name={k} value={v} depth={0} unfoldDepth={unfoldDepth} plainStrings={plainStrings} />)
        : <Leaf value={value} plainStrings={plainStrings} />}
    </div>
  );
}

function Node({ name, value, depth, unfoldDepth, plainStrings }: { name: string; value: unknown; depth: number; unfoldDepth: number; plainStrings: boolean }) {
  const [open, setOpen] = useState(depth < unfoldDepth);
  const container = isContainer(value);
  return (
    <div role="treeitem" aria-expanded={container ? open : undefined}>
      <div className="json-row" style={{ paddingLeft: depth * 14 }} onClick={() => container && setOpen((o) => !o)}>
        {container ? <Icon name={open ? 'chevron-down' : 'chevron-right'} /> : <span className="json-spacer" />}
        <span className="json-key">{name}</span>
        {/* Sections of plain values (headers) are titles, not objects: no colon and no size. */}
        {!(container && plainStrings) && <span className="json-colon">:</span>}
        {container ? !plainStrings && <span className="json-summary">{summary(value)}</span> : <Leaf value={value} plainStrings={plainStrings} />}
      </div>
      {container && open && (
        <div role="group">
          {entries(value).map(([k, v]) => <Node key={k} name={k} value={v} depth={depth + 1} unfoldDepth={unfoldDepth} plainStrings={plainStrings} />)}
        </div>
      )}
    </div>
  );
}

function Leaf({ value, plainStrings }: { value: unknown; plainStrings: boolean }) {
  if (typeof value === 'string') return <span className={plainStrings ? 'json-plain' : 'json-string'}>{plainStrings ? value : JSON.stringify(value)}</span>;
  if (typeof value === 'number') return <span className="json-number">{value}</span>;
  if (typeof value === 'boolean') return <span className="json-boolean">{String(value)}</span>;
  return <span className="json-null">{value === undefined ? 'undefined' : 'null'}</span>;
}

function isContainer(v: unknown): v is object {
  return typeof v === 'object' && v !== null;
}

function entries(v: object): [string, unknown][] {
  return Array.isArray(v) ? v.map((x, i) => [String(i), x]) : Object.entries(v);
}

function summary(v: object): string {
  return Array.isArray(v) ? `Array(${v.length})` : `{${Object.keys(v).length}}`;
}
