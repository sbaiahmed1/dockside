// The State tab's JSON tree as data (docs/vscode/understand/state.md; the plugin's JsonTree): which rows show for a
// value and the paths unfolded, each row's text, folded summaries like Redux DevTools', special values the runtime
// could not put in JSON, and strings holding JSON decoded. The webview draws the rows; this file has no DOM, so the
// plugin's tests replay here.

/** A value JSON cannot hold (undefined, a function, a cut list…): `{"__dockside": text}`. */
export const SPECIAL = '__dockside';
/** A string that held JSON, decoded: `{"__dockside:json": value}`. */
export const JSON_TEXT = `${SPECIAL}:json`;
const MORE = `${SPECIAL}:more`;

export type Key = string | number;
type Obj = Record<string, unknown>;

const isObj = (v: unknown): v is Obj => typeof v === 'object' && v !== null && !Array.isArray(v);
const only = (v: Obj): string | undefined => {
  const keys = Object.keys(v);
  return keys.length === 1 ? keys[0] : undefined;
};

export const isSpecial = (v: unknown): v is Obj => isObj(v) && only(v) === SPECIAL;
export const specialText = (v: Obj): string => (typeof v[SPECIAL] === 'string' ? (v[SPECIAL] as string) : String(v[SPECIAL] ?? ''));
export const isJsonText = (v: unknown): v is Obj => isObj(v) && only(v) === JSON_TEXT;
/** "Map" or "Set" for the runtime's `{"__dockside:Map": [...]}`. */
export function collection(v: unknown): 'Map' | 'Set' | undefined {
  if (!isObj(v)) return undefined;
  const k = only(v);
  return k === `${SPECIAL}:Map` ? 'Map' : k === `${SPECIAL}:Set` ? 'Set' : undefined;
}

/** Has rows under it. */
export function isContainer(v: unknown): boolean {
  if (isSpecial(v)) return false;
  if (isJsonText(v)) return isContainer(v[JSON_TEXT]);
  return Array.isArray(v) || isObj(v);
}

/** A child row: [key] null for an item with no key (a "… N more" marker). */
export interface Child {
  key: Key | null;
  value: unknown;
}

export function children(v: unknown): Child[] {
  if (Array.isArray(v)) return v.map((x, i) => ({ key: isSpecial(x) ? null : i, value: x }));
  if (!isObj(v) || isSpecial(v)) return [];
  const k = only(v);
  // A Map or Set, or decoded JSON: its value's children.
  if (k && k.startsWith(`${SPECIAL}:`) && k !== MORE) return children(v[k]);
  return Object.entries(v).map(([key, value]) => ({ key: key === MORE ? null : key, value }));
}

const count = (n: number, word: string) => `${n} ${word}${n === 1 ? '' : 's'}`;

function short(v: unknown): string {
  if (isSpecial(v)) return specialText(v);
  if (isJsonText(v)) return short(v[JSON_TEXT]);
  if (Array.isArray(v)) return v.length ? `Array(${v.length})` : '[]';
  if (isObj(v)) return Object.keys(v).length ? '{…}' : '{}';
  if (typeof v === 'string') return `"${v.slice(0, 20)}${v.length > 20 ? '…' : ''}"`;
  return v === undefined ? 'undefined' : JSON.stringify(v);
}

/** A folded value's first keys or items, as Redux DevTools shows them: `{ id: 1, name: "Ada", … }`. */
export function summary(v: unknown, budget = 60): string {
  let parts: string[];
  if (Array.isArray(v)) parts = v.map(short);
  else if (isObj(v) && !isSpecial(v) && !isJsonText(v)) parts = Object.entries(v).filter(([k]) => !k.startsWith(SPECIAL)).map(([k, x]) => `${k}: ${short(x)}`);
  else return short(v);
  const [open, close] = Array.isArray(v) ? ['[', ']'] : ['{', '}'];
  if (!parts.length) return open + close;
  let out = '';
  for (const [i, p] of parts.entries()) {
    if (i > 0 && out.length + p.length > budget) {
      out += ', …';
      break;
    }
    if (i > 0) out += ', ';
    out += p;
  }
  return `${open} ${out} ${close}` + (Array.isArray(v) ? `  ${count(v.length, 'item')}` : '');
}

/** How a value shows: [cls] is its colour (json-string, json-number…), [json] marks a decoded JSON string. */
export interface ValueText {
  text: string;
  cls: 'json-string' | 'json-number' | 'json-boolean' | 'json-null' | 'json-special' | 'json-summary' | 'json-plain';
  json?: boolean;
}

export function valueText(v: unknown, expanded: boolean, plainStrings = false): ValueText {
  if (isSpecial(v)) return { text: specialText(v), cls: 'json-special' };
  if (isJsonText(v)) return { ...valueText(v[JSON_TEXT], expanded), json: true };
  if (v === null || v === undefined) return { text: v === null ? 'null' : 'undefined', cls: 'json-null' };
  if (typeof v === 'string') return plainStrings ? { text: v, cls: 'json-plain' } : { text: `"${v}"`, cls: 'json-string' };
  if (typeof v === 'boolean') return { text: String(v), cls: 'json-boolean' };
  if (typeof v === 'number') return { text: String(v), cls: 'json-number' };
  const c = collection(v);
  if (c) {
    const inner = (v as Obj)[`${SPECIAL}:${c}`];
    return { text: `${c}(${Array.isArray(inner) ? inner.length : 0})`, cls: 'json-summary' };
  }
  if (Array.isArray(v)) return { text: expanded ? `[${count(v.length, 'item')}]` : summary(v), cls: 'json-summary' };
  if (isObj(v)) return { text: expanded ? `{${count(Object.keys(v).length, 'key')}}` : summary(v), cls: 'json-summary' };
  return { text: String(v), cls: 'json-plain' };
}

/** A path's id in the set of unfolded paths. */
export const pathId = (path: Key[]): string => JSON.stringify(path);

/** One visible row; [path] is null under a row with no key (it cannot be unfolded or revealed by path). */
export interface Row {
  id: string;
  path: Key[] | null;
  depth: number;
  key: Key | null;
  value: unknown;
  container: boolean;
  open: boolean;
}

/** The rows shown for [root] with the paths in [open] unfolded (the root's own keys are the top rows). */
export function visibleRows(root: unknown, open: ReadonlySet<string>): Row[] {
  const out: Row[] = [];
  const walk = (v: unknown, path: Key[] | null, depth: number, idBase: string) => {
    children(v).forEach((c, i) => {
      const childPath = path && c.key !== null ? [...path, c.key] : null;
      const id = childPath ? pathId(childPath) : `${idBase}/${i}`;
      const container = isContainer(c.value);
      const isOpen = container && !!childPath && open.has(id);
      out.push({ id, path: childPath, depth, key: c.key, value: c.value, container, open: isOpen });
      if (isOpen) walk(c.value, childPath, depth + 1, id);
    });
  };
  if (isContainer(root)) walk(root, [], 0, '');
  else out.push({ id: '~', path: null, depth: 0, key: null, value: root, container: false, open: false });
  return out;
}

/**
 * The paths unfolded when a value is first shown: a lone value (a list of one query) is unfolded down to where there
 * is more than one (at most 4 levels), then [unfoldDepth] levels.
 */
export function initialOpen(root: unknown, unfoldDepth = 0): Set<string> {
  const open = new Set<string>();
  let node = root;
  let path: Key[] = [];
  for (let level = 0; level < 4; level++) {
    const kids = children(node);
    if (kids.length !== 1 || kids[0].key === null || !isContainer(kids[0].value)) break;
    path = [...path, kids[0].key];
    open.add(pathId(path));
    node = kids[0].value;
  }
  const openTo = (v: unknown, p: Key[], level: number) => {
    if (level >= unfoldDepth) return;
    for (const c of children(v)) {
      if (c.key === null || !isContainer(c.value)) continue;
      const cp = [...p, c.key];
      open.add(pathId(cp));
      openTo(c.value, cp, level + 1);
    }
  };
  openTo(root, [], 0);
  return open;
}

/** Every path that can unfold (Expand All). */
export function allOpen(root: unknown): Set<string> {
  const open = new Set<string>();
  const walk = (v: unknown, p: Key[], depth: number) => {
    if (depth > 64) return;
    for (const c of children(v)) {
      if (c.key === null || !isContainer(c.value)) continue;
      const cp = [...p, c.key];
      open.add(pathId(cp));
      walk(c.value, cp, depth + 1);
    }
  };
  walk(root, [], 0);
  return open;
}

/**
 * [open] plus the way to [path], cut where the value has no such key; returns the path that exists (what to select).
 */
export function reveal(root: unknown, path: Key[], open: ReadonlySet<string>): { open: Set<string>; path: Key[] } {
  const next = new Set(open);
  const found: Key[] = [];
  let node = root;
  for (const key of path) {
    const child = children(node).find((c) => c.key !== null && String(c.key) === String(key));
    if (!child) break;
    found.push(child.key!);
    node = child.value;
  }
  for (let i = 1; i < found.length; i++) next.add(pathId(found.slice(0, i)));
  return { open: next, path: found };
}

/** A row as one line of text: `key: value` (the plugin's tests compare these). */
export function rowText(row: Row, plainStrings = false): string {
  const v = valueText(row.value, row.open, plainStrings);
  return (row.key !== null ? `${row.key}: ` : '') + v.text;
}

/** [v] as indented JSON (Copy Value); special values as their text, decoded strings as what they held. */
export function pretty(v: unknown): string {
  if (isSpecial(v)) return specialText(v);
  if (isJsonText(v)) return pretty(v[JSON_TEXT]);
  return JSON.stringify(v, null, 2) ?? 'undefined';
}

/** A path as `clients.list[1].name` (Copy Path). */
export function pathText(path: Key[]): string {
  return path.reduce<string>((acc, k) => (typeof k === 'number' ? `${acc}[${k}]` : acc ? `${acc}.${k}` : k), '');
}

/** [v] with the JSON written inside its strings decoded (redux-persist's slices), marked [JSON_TEXT]. */
export function decodeNested(v: unknown, depth = 0): unknown {
  if (depth > 6) return v;
  if (typeof v === 'string') {
    const t = v.trim();
    if (t.length >= 2 && ((t.startsWith('{') && t.endsWith('}')) || (t.startsWith('[') && t.endsWith(']')))) {
      try {
        return { [JSON_TEXT]: decodeNested(JSON.parse(t), depth + 1) };
      } catch {
        return v;
      }
    }
    return v;
  }
  if (Array.isArray(v)) return v.map((x) => decodeNested(x, depth + 1));
  if (isObj(v) && !isSpecial(v)) return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, decodeNested(x, depth + 1)]));
  return v;
}

/** JSON text parsed, or undefined. */
export function parse(text: string | null | undefined): unknown {
  if (!text?.trim()) return undefined;
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}
