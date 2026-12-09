// The Components tab's tree, as in the plugin's ComponentsPanel: search keeps matches and their ancestors, the first
// tree opens down to the first branch, and the open nodes are kept by id across the app's renders.
import type { Component, Value } from '../../src/protocol/generated';

export interface Row {
  node: Component;
  depth: number;
  /** Children after the search. */
  children: Component[];
  open: boolean;
}

/** The nodes whose name or key contains [query] (case ignored), with their ancestors; every node without a query. */
export function filterTree(roots: Component[], query: string): Component[] {
  const q = query.trim().toLowerCase();
  if (!q) return roots;
  const keep = (n: Component): Component | undefined => {
    const children = (n.children ?? []).map(keep).filter((c): c is Component => !!c);
    const matches = n.name.toLowerCase().includes(q) || !!n.key?.toLowerCase().includes(q);
    return matches || children.length ? { ...n, children } : undefined;
  };
  return roots.map(keep).filter((c): c is Component => !!c);
}

/** The ids to open on a first tree: down the chain of wrappers that have one child each, to the first branch. */
export function singleChain(roots: Component[]): Set<number> {
  const open = new Set<number>();
  let node: Component | undefined = roots[0];
  for (let depth = 0; node && depth < 60; depth++) {
    open.add(node.id);
    const children: Component[] = node.children ?? [];
    if (children.length !== 1) break;
    node = children[0];
  }
  return open;
}

/** The rows shown: every node while searching, else the open ones' children. */
export function visibleRows(roots: Component[], open: Set<number>, all: boolean): Row[] {
  const rows: Row[] = [];
  const walk = (nodes: Component[], depth: number) => {
    for (const node of nodes) {
      const children = node.children ?? [];
      const isOpen = children.length > 0 && (all || open.has(node.id));
      rows.push({ node, depth, children, open: isOpen });
      if (isOpen) walk(children, depth + 1);
    }
  };
  walk(roots, 0);
  return rows;
}

/** The ids from a root down to [id]'s parent, or undefined when the tree does not hold [id]. */
export function ancestorsOf(roots: Component[], id: number): number[] | undefined {
  const path: number[] = [];
  const find = (nodes: Component[]): boolean => {
    for (const n of nodes) {
      if (n.id === id) return true;
      path.push(n.id);
      if (find(n.children ?? [])) return true;
      path.pop();
    }
    return false;
  };
  return find(roots) ? path : undefined;
}

/** Every id with children: Expand All. */
export function parentIds(roots: Component[]): Set<number> {
  const ids = new Set<number>();
  const walk = (nodes: Component[]) => nodes.forEach((n) => {
    if (n.children?.length) {
      ids.add(n.id);
      walk(n.children);
    }
  });
  walk(roots);
  return ids;
}

/** Collapse All keeps the roots open, as the plugin's collapseAll(tree, 1). */
export function rootIds(roots: Component[]): Set<number> {
  return new Set(roots.map((r) => r.id));
}

/**
 * What a developer typed, as JSON (the plugin's parseInput): valid JSON is taken as is; anything else is a string
 * when the value was one. A bare number or literal typed over a string stays a string unless it looks literal.
 * Undefined: not a value.
 */
export function parseInput(text: string, previousKind: string): { value: unknown } | undefined {
  const trimmed = text.trim();
  let json: { value: unknown } | undefined;
  try {
    json = { value: JSON.parse(trimmed) };
  } catch {
    json = undefined;
  }
  const literal = trimmed === 'null' || trimmed === 'true' || trimmed === 'false' || (trimmed !== '' && !Number.isNaN(Number(trimmed)));
  if (json && !(previousKind === 'string' && typeof json.value !== 'string' && json.value !== null && typeof json.value !== 'object' && !literal)) return json;
  if (previousKind === 'string') return { value: text };
  return undefined;
}

/** The text an edit starts from: a string without its quotes. */
export function initialText(item: Value): string {
  if (item.kind !== 'string') return item.preview;
  try {
    const v = JSON.parse(item.preview);
    return typeof v === 'string' ? v : item.preview;
  } catch {
    return item.preview;
  }
}

export function fileName(path: string): string {
  return path.split(/[\\/]/).pop() ?? path;
}
