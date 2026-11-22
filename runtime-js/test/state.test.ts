import { describe, expect, it } from "vitest";
import { installReduxHook, StateTracker } from "../src/state";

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
    expect(source.history.map((h) => [h.label, JSON.parse(h.state).count])).toEqual([["(found)", 0], ["setState", 1], ["setState", 2]]);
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
    expect(store.__tandemLifted).toBe(true);
    const tracker = new StateTracker(Object.assign(g, globalWith({ store })));
    tracker.list();
    store.dispatch({ type: "inc" });
    store.dispatch({ type: "inc" });
    const [source] = tracker.list();
    expect(source.canJump).toBe(true);
    expect(source.history.map((h) => h.label)).toEqual(["(found)", "inc", "inc"]);
    tracker.jump(source.id, source.history[1].seq);
    expect(store.getState()).toEqual({ n: 1 });
  });
});
