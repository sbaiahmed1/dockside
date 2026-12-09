import { describe, expect, it } from "vitest";
import { createRuntime } from "../src/bridge";
import { findNavigationRef, focusedRoute, installRouter, routeNames, routePath } from "../src/router";

const state = {
  index: 0,
  routeNames: ["(tabs)", "modal"],
  routes: [
    {
      name: "(tabs)",
      state: { index: 1, routeNames: ["index", "explore"], routes: [{ name: "index" }, { name: "explore", params: { q: "x" } }] },
    },
  ],
};

function appWithNavigation() {
  const listeners: Array<() => void> = [];
  const calls: any[] = [];
  const navigation = {
    getRootState: () => state,
    navigate: (...args: any[]) => calls.push(args),
    goBack: () => calls.push(["back"]),
    canGoBack: () => true,
    addListener: (_e: string, cb: () => void) => {
      listeners.push(cb);
      return () => {};
    },
  };
  const container: any = { tag: 11, ref: { current: navigation }, child: null, sibling: null };
  const root: any = { tag: 3, child: { tag: 0, child: container, sibling: null }, sibling: null };
  const global: any = {
    __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set([{ current: root }]) },
  };
  return { global, navigation, calls, listeners };
}

describe("router", () => {
  it("finds the navigation container ref in the fiber tree", () => {
    const { global, navigation } = appWithNavigation();
    expect(findNavigationRef(global)).toBe(navigation);
    expect(findNavigationRef({})).toBeNull();
  });

  it("describes the focused route and all route names", () => {
    expect(focusedRoute(state)).toEqual({ names: ["(tabs)", "explore"], params: { q: "x" }, canGoBack: false });
    expect(routeNames(state).map((n) => n.join("/"))).toEqual(["(tabs)", "(tabs)/index", "(tabs)/explore", "modal"]);
  });

  it("navigates nested routes, goes back and reports state changes", () => {
    const app = appWithNavigation();
    const messages: any[] = [];
    app.global.__dockside = (m: string) => messages.push(JSON.parse(m));
    const runtime = createRuntime(app.global);
    installRouter(runtime, app.global);
    const info: any = runtime.call("routerState");
    expect(info.current.names).toEqual(["(tabs)", "explore"]);
    expect(info.current.canGoBack).toBe(true);
    runtime.call("routerNavigate", { names: ["(tabs)", "index"] });
    expect(app.calls[0]).toEqual(["(tabs)", { screen: "index", params: undefined }]);
    expect(runtime.call("routerBack")).toBe(true);
    app.listeners.forEach((l) => l());
    expect(messages.find((m) => m.type === "route")?.payload.names).toEqual(["(tabs)", "explore"]);
  });

  it("follows the app when its root is mounted again (preview closed, activity recreated)", () => {
    const first = appWithNavigation();
    const second = appWithNavigation();
    const home = { index: 0, routeNames: ["index"], routes: [{ name: "index" }] };
    (second.navigation as any).getRootState = () => home;
    const roots = [{ current: first.global.__REACT_DEVTOOLS_GLOBAL_HOOK__.getFiberRoots().values().next().value.current }];
    const global: any = { __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set(roots) } };
    const runtime = createRuntime(global);
    installRouter(runtime, global);
    expect((runtime.call("routerState") as any).current.names).toEqual(["(tabs)", "explore"]);
    // The old root is unmounted and a new one runs the app.
    roots[0].current.child = null;
    roots.push({ current: second.global.__REACT_DEVTOOLS_GLOBAL_HOOK__.getFiberRoots().values().next().value.current });
    expect((runtime.call("routerState") as any).current.names).toEqual(["index"]);
    expect(second.listeners.length).toBe(1);
  });

  it("opens an Expo Router path once the app's navigation is mounted (just after a reload)", async () => {
    const app = appWithNavigation();
    let ready = false;
    (app.navigation as any).isReady = () => ready;
    const opened: string[] = [];
    const router = { navigate: (path: string) => opened.push(path) };
    const modules = new Map([[7, { verboseName: "node_modules/expo-router/build/imperative-api.js", isInitialized: true, publicModule: { exports: { router } } }]]);
    app.global.__r = Object.assign(() => undefined, { getModules: () => modules });
    app.global.setTimeout = setTimeout;
    const runtime = createRuntime(app.global);
    installRouter(runtime, app.global);
    const result = runtime.call("routerOpenPath", { path: "/shop" }) as Promise<boolean>;
    await new Promise<void>((r) => setTimeout(() => r(), 250));
    expect(opened).toEqual([]);
    ready = true;
    expect(await result).toBe(true);
    expect(opened).toEqual(["/shop"]);
  });
});

describe("route paths", () => {
  it("turns Expo Router route names into the screen's path", () => {
    expect(routePath(["__root", "(tabs)", "index"], {})).toBe("/");
    expect(routePath(["__root", "(tabs)", "explore"], {})).toBe("/explore");
    expect(routePath(["__root", "shop/[id]"], { id: 12 })).toBe("/shop/12");
    expect(routePath(["__root", "docs/[...slug]"], { slug: ["a", "b"] })).toBe("/docs/a/b");
  });
});
