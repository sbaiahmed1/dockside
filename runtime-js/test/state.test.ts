import { describe, expect, it } from "vitest";
import { installReduxHook, json, SPECIAL, StateTracker } from "../src/state";

/** A minimal Zustand-like store. */
function zustand<T>(initial: T) {
  let state = initial;
  const listeners = new Set<(s: T) => void>();
  const api: any = {
    getState: () => state,
    getInitialState: () => initial,
    setState: (next: any, replace?: boolean) => {
      const value = typeof next === "function" ? next(state) : next;
      state = replace ? value : { ...state, ...value };
      listeners.forEach((l) => l(state));
    },
    subscribe: (l: (s: T) => void) => (listeners.add(l), () => listeners.delete(l)),
  };
  return api;
}

function globalWith(exports: Record<string, any>) {
  const modules = new Map([[1, { verboseName: "src/stores/counter.ts", isInitialized: true, publicModule: { exports } }]]);
  return { __r: Object.assign(() => null, { getModules: () => modules }), __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map(), getFiberRoots: () => new Set() } } as any;
}

describe("state inspector", () => {
  it("finds a Zustand store among module exports, records changes and travels back", () => {
    const useCounter = zustand({ count: 0 });
    const g = globalWith({ useCounter });
    const tracker = new StateTracker(g);
    tracker.list();
    useCounter.setState({ count: 1 });
    useCounter.setState((s: any) => ({ count: s.count + 1 }));
    const [source] = tracker.list();
    expect(source.kind).toBe("zustand");
    expect(source.name).toBe("useCounter");
    expect(source.history.map((h) => h.label)).toEqual(["(found)", "setState", "setState"]);
    expect(source.history.map((h) => JSON.parse(tracker.stateAt(source.id, h.seq)!).count)).toEqual([0, 1, 2]);
    expect(JSON.parse(source.history[1].diff)).toEqual([{ p: ["count"], k: "changed", b: 0, a: 1 }]);
    expect(tracker.jump(source.id, source.history[0].seq)).toBe(true);
    expect(useCounter.getState()).toEqual({ count: 0 });
  });

  it("lets Redux stores made after the hook is installed travel in time", () => {
    const g: any = {};
    installReduxHook(g);
    // As Redux Toolkit does: composeWithDevTools(options)(...enhancers)(createStore)(reducer).
    const createStore = (reducer: any) => {
      let state = reducer(undefined, { type: "@@INIT" });
      return {
        getState: () => state,
        dispatch: (a: any) => ((state = reducer(state, a)), a),
        subscribe: () => () => {},
        replaceReducer: () => {},
      };
    };
    const reducer = (s = { n: 0 }, a: any) => (a.type === "inc" ? { n: s.n + 1 } : s);
    const store = g.__REDUX_DEVTOOLS_EXTENSION_COMPOSE__({ trace: false })()(createStore)(reducer);
    expect(store.__docksideLifted).toBe(true);
    const tracker = new StateTracker(Object.assign(g, globalWith({ store })));
    tracker.list();
    store.dispatch({ type: "inc" });
    store.dispatch({ type: "inc" });
    const [source] = tracker.list();
    expect(source.canJump).toBe(true);
    expect(source.history.map((h) => h.label)).toEqual(["(found)", "inc", "inc"]);
    expect(source.history[1].changes).toBe(1);
    tracker.jump(source.id, source.history[1].seq);
    expect(store.getState()).toEqual({ n: 1 });
  });

  it("labels thunks and records what each action carried and changed", () => {
    const g: any = {};
    installReduxHook(g);
    const createStore = (reducer: any) => {
      let state = reducer(undefined, { type: "@@INIT" });
      const store: any = {
        getState: () => state,
        dispatch: (a: any) => (typeof a === "function" ? a(store.dispatch) : ((state = reducer(state, a)), a)),
        subscribe: () => () => {},
        replaceReducer: () => {},
      };
      return store;
    };
    const initial = { clients: { list: [{ id: 1, name: "Ada" }], selected: null as number | null }, ui: { theme: "light" } };
    const reducer = (s = initial, a: any) => {
      if (a.type === "clients/select") return { ...s, clients: { ...s.clients, selected: a.payload } };
      if (a.type === "clients/add") return { ...s, clients: { ...s.clients, list: [...s.clients.list, a.payload] } };
      return s;
    };
    const store = g.__REDUX_DEVTOOLS_EXTENSION_COMPOSE__()(createStore)(reducer);
    const tracker = new StateTracker(Object.assign(g, globalWith({ store })));
    tracker.list();
    store.dispatch(function loadClients() {});
    store.dispatch({ type: "clients/select", payload: 1 });
    store.dispatch({ type: "clients/add", payload: { id: 2, name: "Grace" }, meta: { requestId: "x" } });
    const [source] = tracker.list();
    const [, thunk, select, add] = source.history;
    expect(thunk.label).toBe("thunk loadClients");
    expect(thunk.thunk).toBe(true);
    expect(thunk.changes).toBe(0);
    expect(JSON.parse(select.payload!)).toBe(1);
    expect(JSON.parse(select.diff)).toEqual([{ p: ["clients", "selected"], k: "changed", b: null, a: 1 }]);
    expect(JSON.parse(add.payload!)).toEqual({ payload: { id: 2, name: "Grace" }, meta: { requestId: "x" } });
    expect(JSON.parse(add.diff)).toEqual([{ p: ["clients", "list", 1], k: "added", a: { id: 2, name: "Grace" } }]);
  });

  it("keeps any value valid JSON: cycles, functions, undefined and long lists", () => {
    const cyclic: any = { name: "a", fn() {}, missing: undefined, list: Array.from({ length: 400 }, (_, i) => i) };
    cyclic.self = cyclic;
    const value = JSON.parse(json(cyclic)) as any;
    expect(value.self).toEqual({ [SPECIAL]: "[circular]" });
    expect(value.fn).toEqual({ [SPECIAL]: "ƒ fn()" });
    expect(value.missing).toEqual({ [SPECIAL]: "undefined" });
    expect(value.list).toHaveLength(301);
    expect(value.list[300]).toEqual({ [SPECIAL]: "… 100 more" });
  });
});
