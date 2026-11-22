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
  /** The state after it, as JSON (shortened). */
  state: string;
  payload?: string;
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

/** JSON of any value: cycles, functions and large structures shortened. */
export function preview(value: unknown, limit = 20_000): string {
  const seen = new WeakSet<object>();
  let text: string;
  try {
    text = JSON.stringify(value, (_k, v) => {
      if (typeof v === "function") return `ƒ ${v.name || "anonymous"}`;
      if (typeof v === "bigint") return `${v}n`;
      if (v && typeof v === "object") {
        if (seen.has(v)) return "[circular]";
        seen.add(v);
        if (v instanceof Map) return { "[Map]": [...v.entries()] };
        if (v instanceof Set) return { "[Set]": [...v.values()] };
      }
      return v;
    }, 2) ?? "undefined";
  } catch (e) {
    text = `[unreadable: ${String(e)}]`;
  }
  return text.length > limit ? `${text.slice(0, limit)}…` : text;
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

  private push(source: Source, label: string, state: unknown, payload?: unknown) {
    source.history.push({ seq: ++seq, t: Date.now(), label, state: preview(state), payload: payload === undefined ? undefined : preview(payload, 2000) });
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
            if (action?.type !== JUMP) tracker.push(source, String(action?.type ?? "(thunk)"), h.getState(), action?.payload);
          } catch {
            // never interfere with the app
          }
          return result;
        };
        // Time travel needs the store to have been made with Tandem's devtools hook (after a reload).
        source.canJump = () => h.__tandemLifted === true;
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
              tracker.push(source, `${event.type} ${preview(event.query?.queryKey, 200)}${event.action?.type ? ` (${event.action.type})` : ""}`, tracker.queries(h));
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
      return { id: s.id, kind: s.kind, name: s.name, canJump: s.canJump(), state: preview(current), history: s.history };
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

const JUMP = "@@TANDEM/JUMP_TO_STATE";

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
    store.__tandemLifted = true;
    return store;
  };
  global.__REDUX_DEVTOOLS_EXTENSION_COMPOSE__ = (...args: any[]) => (args.length === 1 && args[0] && typeof args[0] === "object" && !Array.isArray(args[0]) && typeof args[0] !== "function" ? composer : composer(...args));
}

export function installState(runtime: Runtime, global: any) {
  installReduxHook(global);
  const tracker: StateTracker = global.__TANDEM_STATE__ instanceof StateTracker ? global.__TANDEM_STATE__ : (global.__TANDEM_STATE__ = new StateTracker(global));
  // Stores are found as soon as their modules load, so their changes are recorded from then on.
  const discover = () => {
    try {
      tracker.discover();
    } catch {
      // never interfere with the app
    }
  };
  discover();
  if (!global.__TANDEM_STATE_TIMER__ && typeof global.setInterval === "function") global.__TANDEM_STATE_TIMER__ = global.setInterval(() => global.__TANDEM_STATE__?.discover?.(), 3000);
  runtime.register("stateList", () => tracker.list());
  runtime.register("stateJump", (args: { id: string; seq: number }) => tracker.jump(args.id, args.seq));
  runtime.register("stateQuery", (args: { id: string; action: "refetch" | "invalidate"; key: string }) => tracker.query(args.id, args.action, args.key));
}
