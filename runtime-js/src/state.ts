import type { Runtime } from "./bridge";
import { metroModules } from "./conditions";
import { fiberRoots } from "./fiber";

/**
 * The app's state libraries: Redux stores, Zustand stores, Jotai atoms and React Query clients, with
 * a history of their changes and time travel. Stores are found among the app's module exports and,
 * for Redux and React Query, in the props of their providers.
 */

export type Kind = "redux" | "zustand" | "jotai" | "react-query";

export interface HistoryEntry {
  seq: number;
  t: number;
  /** The action type (Redux), "setState" (Zustand), "set" (Jotai) or the cache event (React Query). */
  label: string;
  /** A Redux thunk (a function dispatched): it changes nothing itself, the actions it dispatches do. */
  thunk?: boolean;
  /** The action's payload, as JSON of [plain]. */
  payload?: string;
  /** What changed from the entry before, as JSON of [Change]s (at most MAX_CHANGES). */
  diff: string;
  /** How many changes there were (more than listed in [diff] when it was cut). */
  changes: number;
}

/** One changed value: its path from the state's root, and the values before and after (plain). */
export interface Change {
  p: (string | number)[];
  k: "changed" | "added" | "removed";
  b?: unknown;
  a?: unknown;
}

interface Source {
  id: string;
  kind: Kind;
  name: string;
  handle: any;
  /** Jotai: the store the atom lives in. */
  store?: any;
  history: HistoryEntry[];
  /** The state objects of [history], for time travel (same order). */
  raw: unknown[];
  canJump: () => boolean;
}

const MAX_HISTORY = 100;
let seq = 0;

/** A value JSON cannot hold (undefined, a function, a cut list…), shown as its text. */
export const SPECIAL = "__dockside";
const special = (text: string) => ({ [SPECIAL]: text });

export interface Limits {
  depth: number;
  items: number;
  string: number;
  /** Values in all, shared by the whole call. */
  nodes: number;
}

const STATE_LIMITS: Limits = { depth: 14, items: 300, string: 2000, nodes: 25_000 };
const SMALL_LIMITS: Limits = { depth: 6, items: 50, string: 500, nodes: 1500 };

/**
 * A JSON-safe copy of any value, cut to [limits] (depth, list length, string length, size) so it stays
 * valid JSON however large or cyclic the value is. What JSON cannot hold becomes a [SPECIAL] object.
 */
export function plain(value: unknown, limits: Limits = STATE_LIMITS): unknown {
  let nodes = limits.nodes;
  const path = new Set<object>();
  const walk = (v: unknown, depth: number): unknown => {
    nodes--;
    if (v === null || typeof v === "boolean") return v;
    if (typeof v === "number") return Number.isFinite(v) ? v : special(String(v));
    if (typeof v === "string") return v.length > limits.string ? `${v.slice(0, limits.string)}… (${v.length} characters)` : v;
    if (v === undefined) return special("undefined");
    if (typeof v === "bigint") return special(`${v}n`);
    if (typeof v === "symbol") return special(String(v));
    if (typeof v === "function") return special(`ƒ ${v.name || "anonymous"}()`);
    const o = v as any;
    if (path.has(o)) return special("[circular]");
    if (o instanceof Date) return special(Number.isNaN(o.getTime()) ? "Invalid Date" : o.toISOString());
    if (o instanceof Error) return special(`${o.name}: ${o.message}`);
    if (depth >= limits.depth || nodes <= 0) return special(Array.isArray(o) ? `Array(${o.length})` : "{…}");
    path.add(o);
    try {
      if (o instanceof Map) return { [`${SPECIAL}:Map`]: walk([...o.entries()], depth + 1) };
      if (o instanceof Set) return { [`${SPECIAL}:Set`]: walk([...o.values()], depth + 1) };
      if (Array.isArray(o)) {
        const out: unknown[] = [];
        for (let i = 0; i < o.length; i++) {
          if (i >= limits.items || nodes <= 0) {
            out.push(special(`… ${o.length - i} more`));
            break;
          }
          out.push(walk(o[i], depth + 1));
        }
        return out;
      }
      const out: Record<string, unknown> = {};
      let keys: string[];
      try {
        keys = Object.keys(o);
      } catch {
        return special("[unreadable]");
      }
      for (let i = 0; i < keys.length; i++) {
        if (i >= limits.items || nodes <= 0) {
          out[`${SPECIAL}:more`] = special(`… ${keys.length - i} more keys`);
          break;
        }
        let item: unknown;
        try {
          item = o[keys[i]];
        } catch (e) {
          item = special(`[unreadable: ${String(e)}]`);
        }
        out[keys[i]] = walk(item, depth + 1);
      }
      return out;
    } finally {
      path.delete(o);
    }
  };
  return walk(value, 0);
}

export const json = (value: unknown, limits?: Limits) => JSON.stringify(plain(value, limits));

const MAX_CHANGES = 100;

function container(v: unknown): v is object {
  if (!v || typeof v !== "object") return false;
  const proto = Object.getPrototypeOf(v);
  return Array.isArray(v) || proto === Object.prototype || proto === null;
}

/**
 * What changed from [before] to [after], as paths. Unchanged parts are skipped by identity first:
 * Redux, Zustand and Jotai keep them as the same objects, so this costs only what changed.
 */
export function diff(before: unknown, after: unknown, max = MAX_CHANGES): { changes: Change[]; count: number } {
  const changes: Change[] = [];
  let count = 0;
  const add = (c: Change) => {
    count++;
    if (changes.length < max) changes.push(c);
  };
  const walk = (b: unknown, a: unknown, p: (string | number)[], depth: number) => {
    if (Object.is(b, a)) return;
    if (container(b) && container(a) && Array.isArray(b) === Array.isArray(a) && depth < 30) {
      const bo = b as any;
      const ao = a as any;
      if (Array.isArray(ao)) {
        const n = Math.max(bo.length, ao.length);
        for (let i = 0; i < n; i++) {
          if (i >= bo.length) add({ p: [...p, i], k: "added", a: plain(ao[i], SMALL_LIMITS) });
          else if (i >= ao.length) add({ p: [...p, i], k: "removed", b: plain(bo[i], SMALL_LIMITS) });
          else walk(bo[i], ao[i], [...p, i], depth + 1);
        }
      } else {
        for (const k of Object.keys(bo)) {
          if (!(k in ao)) add({ p: [...p, k], k: "removed", b: plain(bo[k], SMALL_LIMITS) });
          else walk(bo[k], ao[k], [...p, k], depth + 1);
        }
        for (const k of Object.keys(ao)) if (!(k in bo)) add({ p: [...p, k], k: "added", a: plain(ao[k], SMALL_LIMITS) });
      }
      return;
    }
    // Leaves, or containers of different shapes: equal content is no change (React Query copies its data).
    if (JSON.stringify(plain(b, SMALL_LIMITS)) === JSON.stringify(plain(a, SMALL_LIMITS))) return;
    add({ p, k: "changed", b: plain(b, SMALL_LIMITS), a: plain(a, SMALL_LIMITS) });
  };
  try {
    walk(before, after, [], 0);
  } catch {
    // a getter that throws: what was found so far
  }
  return { changes, count };
}

function isZustand(v: any) {
  return v && (typeof v === "function" || typeof v === "object") && ["getState", "setState", "subscribe", "getInitialState"].every((k) => typeof v[k] === "function");
}

function isRedux(v: any) {
  return v && typeof v === "object" && ["getState", "dispatch", "subscribe", "replaceReducer"].every((k) => typeof v[k] === "function");
}

function isAtom(v: any) {
  return v && typeof v === "object" && typeof v.read === "function" && typeof v.toString === "function" && /^atom\d+/.test(String(v.toString()));
}

function isQueryClient(v: any) {
  return v && typeof v === "object" && typeof v.getQueryCache === "function" && typeof v.invalidateQueries === "function";
}

function isJotaiStore(v: any) {
  return v && typeof v === "object" && ["get", "set", "sub"].every((k) => typeof v[k] === "function");
}

export class StateTracker {
  sources = new Map<string, Source>();
  private known = new WeakMap<object, string>();

  constructor(private global: any) {}

  private push(source: Source, label: string, state: unknown, payload?: unknown, thunk = false) {
    const first = source.raw.length === 0;
    const { changes, count } = first ? { changes: [], count: 0 } : diff(source.raw[source.raw.length - 1], state);
    source.history.push({
      seq: ++seq,
      t: Date.now(),
      label,
      thunk: thunk || undefined,
      payload: payload === undefined ? undefined : json(payload, SMALL_LIMITS),
      diff: JSON.stringify(changes),
      changes: count,
    });
    source.raw.push(state);
    if (source.history.length > MAX_HISTORY) {
      source.history.shift();
      source.raw.shift();
    }
  }

  private add(kind: Kind, name: string, handle: any, store?: any): Source | null {
    if (this.known.has(handle)) return this.sources.get(this.known.get(handle)!) ?? null;
    const id = `${kind}:${this.sources.size + 1}`;
    const source: Source = { id, kind, name, handle, store, history: [], raw: [], canJump: () => false };
    this.known.set(handle, id);
    this.sources.set(id, source);
    this.instrument(source);
    return source;
  }

  private instrument(source: Source) {
    const tracker = this;
    const h = source.handle;
    switch (source.kind) {
      case "zustand": {
        this.push(source, "(found)", h.getState());
        // The store's own actions call its internal set, not api.setState: subscribe to see every change.
        h.subscribe((state: unknown) => {
          try {
            tracker.push(source, "setState", state);
          } catch {
            // never interfere with the app
          }
        });
        source.canJump = () => true;
        break;
      }
      case "redux": {
        this.push(source, "(found)", h.getState());
        const original = h.dispatch;
        h.dispatch = function (this: any, action: any, ...rest: any[]) {
          const result = original.call(this, action, ...rest);
          try {
            if (typeof action === "function") tracker.push(source, action.name ? `thunk ${action.name}` : "thunk", h.getState(), undefined, true);
            else if (action?.type !== JUMP) tracker.push(source, String(action?.type ?? "(unknown)"), h.getState(), reduxPayload(action));
          } catch {
            // never interfere with the app
          }
          return result;
        };
        // Time travel needs the store to have been made with Dockside's devtools hook (after a reload).
        source.canJump = () => h.__docksideLifted === true;
        break;
      }
      case "jotai": {
        const store = source.store;
        this.push(source, "(found)", store.get(h));
        store.sub(h, () => {
          try {
            tracker.push(source, "set", store.get(h));
          } catch {
            // never interfere with the app
          }
        });
        source.canJump = () => typeof h.write === "function" && "init" in h;
        break;
      }
      case "react-query": {
        const cache = h.getQueryCache();
        this.push(source, "(found)", this.queries(h));
        cache.subscribe((event: any) => {
          try {
            if (event?.type === "updated" || event?.type === "added" || event?.type === "removed") {
              tracker.push(source, `${event.type} ${JSON.stringify(plain(event.query?.queryKey, SMALL_LIMITS))}${event.action?.type ? ` (${event.action.type})` : ""}`, tracker.queries(h));
            }
          } catch {
            // never interfere with the app
          }
        });
        break;
      }
    }
  }

  /** React Query's queries as plain data: key, status, when updated, and the data. */
  queries(client: any) {
    return client.getQueryCache().getAll().map((q: any) => ({
      key: q.queryKey,
      status: q.state.status,
      fetchStatus: q.state.fetchStatus,
      updatedAt: q.state.dataUpdatedAt,
      stale: typeof q.isStale === "function" ? q.isStale() : undefined,
      data: q.state.data,
      error: q.state.error ? String(q.state.error) : undefined,
    }));
  }

  /** Finds stores among the app's module exports (not node_modules) and providers' props. */
  discover() {
    const metro = this.global.__r;
    const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
    modules?.forEach((m: any) => {
      const path: string = m?.verboseName ?? "";
      if (!m?.isInitialized || !path || path.includes("node_modules")) return;
      const exports = m.publicModule?.exports;
      if (!exports || typeof exports !== "object") return;
      const file = path.split("/").pop()!.replace(/\.[jt]sx?$/, "");
      for (const key of Object.keys(exports)) {
        let value: any;
        try {
          value = exports[key];
        } catch {
          continue;
        }
        const name = key === "default" ? file : key;
        if (isZustand(value)) this.add("zustand", name, value);
        else if (isRedux(value)) this.add("redux", name, value);
        else if (isQueryClient(value)) this.add("react-query", name, value);
        else if (isAtom(value)) {
          const store = this.jotaiStore();
          if (store) this.add("jotai", value.debugLabel ?? name, value, store);
        }
      }
    });
    for (const root of fiberRoots(this.global)) {
      const stack: any[] = root.current ? [root.current] : [];
      while (stack.length > 0) {
        const f = stack.pop();
        const p = f.memoizedProps;
        if (p && typeof p === "object") {
          if (isRedux(p.store)) this.add("redux", "store (Provider)", p.store);
          if (isQueryClient(p.client)) this.add("react-query", "QueryClient (Provider)", p.client);
        }
        if (f.sibling) stack.push(f.sibling);
        if (f.child) stack.push(f.child);
      }
    }
  }

  private jotaiStore(): any {
    for (const exports of metroModules(this.global, /node_modules\/jotai\/(dist\/)?(vanilla|index)\.js$/)) {
      if (typeof exports?.getDefaultStore === "function") {
        const store = exports.getDefaultStore();
        if (isJotaiStore(store)) return store;
      }
    }
    return null;
  }

  list() {
    this.discover();
    return [...this.sources.values()].map((s) => {
      const current = this.current(s);
      return { id: s.id, kind: s.kind, name: s.name, canJump: s.canJump(), state: json(current), history: s.history };
    });
  }

  current(s: Source): unknown {
    switch (s.kind) {
      case "zustand":
      case "redux":
        return s.handle.getState();
      case "jotai":
        return s.store.get(s.handle);
      case "react-query":
        return this.queries(s.handle);
    }
  }

  /** The state after history entry [seq], as JSON of [plain]. */
  stateAt(id: string, entrySeq: number): string | null {
    const s = this.sources.get(id);
    const index = s ? s.history.findIndex((h) => h.seq === entrySeq) : -1;
    return s && index >= 0 ? json(s.raw[index]) : null;
  }

  /** Puts a store back to the state after history entry [seq]. */
  jump(id: string, entrySeq: number): boolean {
    const s = this.sources.get(id);
    if (!s || !s.canJump()) return false;
    const index = s.history.findIndex((h) => h.seq === entrySeq);
    if (index < 0) return false;
    const state = s.raw[index];
    switch (s.kind) {
      case "zustand":
        s.handle.setState(state, true);
        return true;
      case "jotai":
        s.store.set(s.handle, state);
        return true;
      case "redux":
        s.handle.dispatch({ type: JUMP, state });
        this.push(s, `(jumped to #${entrySeq})`, s.handle.getState());
        return true;
      default:
        return false;
    }
  }

  /** React Query: refetch or invalidate the queries with [key] (JSON of the query key). */
  query(id: string, action: "refetch" | "invalidate", key: string): boolean {
    const s = this.sources.get(id);
    if (!s || s.kind !== "react-query") return false;
    const queryKey = JSON.parse(key);
    if (action === "invalidate") s.handle.invalidateQueries({ queryKey });
    else s.handle.refetchQueries({ queryKey });
    return true;
  }
}

const JUMP = "@@DOCKSIDE/JUMP_TO_STATE";

/** What an action carries besides its type: the payload, or the whole action when it has other fields. */
function reduxPayload(action: any): unknown {
  if (!action || typeof action !== "object") return undefined;
  const { type: _type, ...rest } = action;
  const keys = Object.keys(rest);
  if (keys.length === 0) return undefined;
  return keys.length === 1 && keys[0] === "payload" ? rest.payload : rest;
}

/**
 * The Redux DevTools hook Redux Toolkit's configureStore (and redux's composeWithDevTools) looks for:
 * the stores made after it is installed get a reducer that can be told which state to take.
 */
export function installReduxHook(global: any) {
  if (global.__REDUX_DEVTOOLS_EXTENSION_COMPOSE__) return;
  const compose = (...fns: any[]) => (fns.length === 0 ? (x: any) => x : fns.reduce((a, b) => (...args: any[]) => a(b(...args))));
  const lift = (reducer: any) => (state: any, action: any) => (action?.type === JUMP ? action.state : reducer(state, action));
  const composer = (...enhancers: any[]) => (createStore: any) => (reducer: any, preloaded?: any) => {
    const store = compose(...enhancers)(createStore)(lift(reducer), preloaded);
    const replace = store.replaceReducer;
    store.replaceReducer = (next: any) => replace(lift(next));
    store.__docksideLifted = true;
    return store;
  };
  global.__REDUX_DEVTOOLS_EXTENSION_COMPOSE__ = (...args: any[]) => (args.length === 1 && args[0] && typeof args[0] === "object" && !Array.isArray(args[0]) && typeof args[0] !== "function" ? composer : composer(...args));
}

export function installState(runtime: Runtime, global: any) {
  installReduxHook(global);
  const tracker: StateTracker = global.__DOCKSIDE_STATE__ instanceof StateTracker ? global.__DOCKSIDE_STATE__ : (global.__DOCKSIDE_STATE__ = new StateTracker(global));
  // Stores are found as soon as their modules load, so their changes are recorded from then on.
  const discover = () => {
    try {
      tracker.discover();
    } catch {
      // never interfere with the app
    }
  };
  discover();
  if (!global.__DOCKSIDE_STATE_TIMER__ && typeof global.setInterval === "function") global.__DOCKSIDE_STATE_TIMER__ = global.setInterval(() => global.__DOCKSIDE_STATE__?.discover?.(), 3000);
  runtime.register("stateList", () => tracker.list());
  runtime.register("stateAt", (args: { id: string; seq: number }) => tracker.stateAt(args.id, args.seq));
  runtime.register("stateJump", (args: { id: string; seq: number }) => tracker.jump(args.id, args.seq));
  runtime.register("stateQuery", (args: { id: string; action: "refetch" | "invalidate"; key: string }) => tracker.query(args.id, args.action, args.key));
}
