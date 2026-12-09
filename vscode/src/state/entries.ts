// The State tab's action log and changes as text (docs/vscode/understand/state.md; the plugin's StatePanel renderers).
import type { StateChangeInfo, StateEntryInfo, StateSourceInfo } from '../protocol/generated';
import { isJsonText, isSpecial, JSON_TEXT, specialText, summary } from './json';

const KINDS: Record<string, string> = { redux: 'Redux', zustand: 'Zustand', jotai: 'Jotai', 'react-query': 'React Query' };

export const kindName = (kind: string): string => KINDS[kind] ?? kind;

/** The store picker's text: `store · Redux`. */
export const storeTitle = (s: Pick<StateSourceInfo, 'name' | 'kind'>): string => `${s.name}  ·  ${kindName(s.kind)}`;

/** Time travel works for these kinds (Redux only when its store was made through Dockside's hook: canJump). */
export const JUMP_KINDS = ['redux', 'zustand', 'jotai'];

export const JUMP_HELP = 'Redux time travel needs the store made with Dockside connected: reload JavaScript (the store is made again, through Dockside\'s devtools hook).';

/** Greyed in the log: thunks, and entries that changed nothing (but the first one, "(found)"). */
export const isQuiet = (e: Pick<StateEntryInfo, 'thunk' | 'changeCount' | 'label'>): boolean => e.thunk || (e.changeCount === 0 && e.label !== '(found)');

/** The action type split where it is shown lighter: `clients/` and `select`. Thunks get "ƒ " and no split. */
export function labelParts(e: Pick<StateEntryInfo, 'thunk' | 'label'>): { prefix: string; name: string } {
  if (e.thunk) return { prefix: 'ƒ ', name: e.label };
  const slash = e.label.lastIndexOf('/');
  return slash < 0 ? { prefix: '', name: e.label } : { prefix: e.label.slice(0, slash + 1), name: e.label.slice(slash + 1) };
}

export const changesText = (n: number): string => `${n} change${n === 1 ? '' : 's'}`;

/** `HH:mm:ss.SSS` in the local time. */
export function clockText(time: number): string {
  const d = new Date(time);
  const two = (n: number) => String(n).padStart(2, '0');
  return `${two(d.getHours())}:${two(d.getMinutes())}:${two(d.getSeconds())}.${String(d.getMilliseconds()).padStart(3, '0')}`;
}

/** A changed value on one line: objects summed up, strings quoted and cut at 120 characters. */
export function oneLine(v: unknown): string {
  if (isSpecial(v)) return specialText(v);
  if (isJsonText(v)) return oneLine(v[JSON_TEXT]);
  if (typeof v === 'object' && v !== null) return summary(v, 80);
  if (typeof v === 'string') return `"${v.length > 120 ? `${v.slice(0, 120)}…` : v}"`;
  return v === undefined ? 'undefined' : JSON.stringify(v);
}

/** A change's parts: the old value struck through, the new one; "added"/"removed" when one side is missing. */
export function changeParts(c: Pick<StateChangeInfo, 'kind' | 'before' | 'after'>): { word?: string; before?: string; after?: string } {
  if (c.kind === 'added') return { word: 'added', after: oneLine(c.after) };
  if (c.kind === 'removed') return { word: 'removed', before: oneLine(c.before) };
  return { before: oneLine(c.before), after: oneLine(c.after) };
}

/** The empty text of the Diff tab. */
export function noChangesText(e: Pick<StateEntryInfo, 'thunk'> | undefined): string {
  if (!e) return 'No changes recorded yet';
  return e.thunk ? 'A thunk changes nothing itself: the actions it dispatches do' : 'Nothing changed';
}

/** The log newest first, filtered by label (case ignored). */
export function shownEntries(history: StateEntryInfo[], filter: string): StateEntryInfo[] {
  const f = filter.trim().toLowerCase();
  return [...history].reverse().filter((e) => !f || e.label.toLowerCase().includes(f));
}

/** The same history (by sequence numbers): the view need not change. */
export const sameHistory = (a: StateEntryInfo[] | undefined, b: StateEntryInfo[]): boolean =>
  !!a && a.length === b.length && a.every((e, i) => e.seq === b[i].seq);
