import { describe, expect, it } from "vitest";
import { inHiddenScreen, inspectAt, rootHostInstance } from "../src/inspector";
import type { Fiber } from "../src/fiber";

function fiber(partial: Partial<Fiber>): Fiber {
  return { tag: 0, type: null, stateNode: null, return: null, child: null, sibling: null, ...partial } as Fiber;
}

function fakeApp() {
  const rootView: any = { getBoundingClientRect: () => ({ width: 400, height: 800 }) };
  const app = fiber({ tag: 0, type: function App() {}, _debugStack: { stack: "Error\n    at App (http://localhost:8081/index.bundle:10:5)" } });
  const button = fiber({
    tag: 0,
    type: { displayName: "PrimaryButton" },
    _debugOwner: app,
    _debugStack: { stack: "Error\n    at Home (http://localhost:8081/index.bundle:42:7)" },
  });
  const text = fiber({ tag: 5, type: "RCTText", _debugOwner: button, _debugSource: { fileName: "/app/Button.tsx", lineNumber: 12 } });
  const host = fiber({ tag: 5, type: "RCTView", stateNode: { node: {}, canonical: { publicInstance: rootView } } });
  rootView.__internalInstanceHandle = host;
  const rootFiber = fiber({ tag: 3, child: app });
  app.child = host;
  host.return = app;
  app.return = rootFiber;
  let requested: number[] = [];
  const hook = {
    renderers: new Map([[1, {
      rendererConfig: {
        getInspectorDataForViewAtPoint: (_root: any, x: number, y: number, cb: (d: any) => void) => {
          requested = [x, y];
          cb({ hierarchy: [{ name: "App" }, { name: "Text" }], frame: { left: 10, top: 20, width: 100, height: 30 }, closestInstance: text });
        },
      },
    }]]),
    getFiberRoots: () => new Set([{ current: rootFiber }]),
  };
  return { global: { __REACT_DEVTOOLS_GLOBAL_HOOK__: hook }, rootView, requested: () => requested };
}

describe("inspector", () => {
  it("finds the root host view through the fiber roots", () => {
    const { global, rootView } = fakeApp();
    expect(rootHostInstance(global)).toBe(rootView);
  });

  it("converts the point to root coordinates and returns the owner chain with creation sites", async () => {
    const app = fakeApp();
    const result = await inspectAt(app.global, 0.5, 0.25);
    expect(app.requested()).toEqual([200, 200]);
    expect(result.root).toEqual({ width: 400, height: 800 });
    expect(result.frame).toEqual({ x: 10, y: 20, width: 100, height: 30 });
    expect(result.items.map((i) => i.name)).toEqual(["RCTText", "PrimaryButton", "App"]);
    expect(result.items[0].host).toBe(true);
    expect(result.items[0].source).toEqual({ file: "/app/Button.tsx", line: 12, column: 0 });
    expect(result.items[1].stack).toContain("index.bundle:42:7");
  });

  it("asks only the renderer that owns the root view", async () => {
    const app = fakeApp();
    const hook = app.global.__REACT_DEVTOOLS_GLOBAL_HOOK__ as any;
    const fabric = hook.renderers.get(1);
    let legacyCalls = 0;
    const legacy = { rendererConfig: { getInspectorDataForViewAtPoint: () => { legacyCalls++; } } };
    const ownRoots = hook.getFiberRoots;
    hook.renderers = new Map([[1, legacy], [2, fabric]]);
    hook.getFiberRoots = (id: number) => (id === 2 ? ownRoots() : new Set());
    const result = await inspectAt(app.global, 0.5, 0.25);
    expect(legacyCalls).toBe(0);
    expect(result.items.map((i) => i.name)[0]).toBe("RCTText");
  });

  it("skips a root whose views left the screen and prefers the largest root", async () => {
    const app = fakeApp();
    const hook = app.global.__REACT_DEVTOOLS_GLOBAL_HOOK__ as any;
    const appRoots: Set<any> = hook.getFiberRoots();
    // A LogBox surface that was closed: its view's native node is gone.
    const gone: any = { getBoundingClientRect: () => ({ width: 400, height: 800 }) };
    const goneHost = fiber({ tag: 5, type: "RCTView", stateNode: { node: null, canonical: { publicInstance: gone } } });
    gone.__internalInstanceHandle = goneHost;
    // A small overlay root mounted after the app.
    const toast: any = { getBoundingClientRect: () => ({ width: 400, height: 60 }) };
    const toastHost = fiber({ tag: 5, type: "RCTView", stateNode: { node: {}, canonical: { publicInstance: toast } } });
    toast.__internalInstanceHandle = toastHost;
    hook.getFiberRoots = () => new Set([...appRoots, { current: fiber({ tag: 3, child: toastHost }) }, { current: fiber({ tag: 3, child: goneHost }) }]);
    expect(rootHostInstance(app.global)).toBe(app.rootView);
    const result = await inspectAt(app.global, 0.5, 0.25);
    expect(result.items[0].name).toBe("RCTText");
  });

  it("tries the next root when nothing is found in the first", async () => {
    const app = fakeApp();
    const hook = app.global.__REACT_DEVTOOLS_GLOBAL_HOOK__ as any;
    const appRoots: Set<any> = hook.getFiberRoots();
    const other: any = { getBoundingClientRect: () => ({ width: 400, height: 800 }) };
    const otherHost = fiber({ tag: 5, type: "RCTView", stateNode: { node: {}, canonical: { publicInstance: other } } });
    other.__internalInstanceHandle = otherHost;
    hook.getFiberRoots = () => new Set([...appRoots, { current: fiber({ tag: 3, child: otherHost }) }]);
    const fabric = hook.renderers.get(1);
    const answer = fabric.rendererConfig.getInspectorDataForViewAtPoint;
    fabric.rendererConfig.getInspectorDataForViewAtPoint = (root: any, x: number, y: number, cb: (d: any) => void) =>
      root === other ? cb({ hierarchy: [] }) : answer(root, x, y, cb);
    const result = await inspectAt(app.global, 0.5, 0.25);
    expect(result.items[0].name).toBe("RCTText");
  });

  it("returns nothing without a DevTools hook", async () => {
    const result = await inspectAt({}, 0.5, 0.5);
    expect(result.items).toEqual([]);
  });

  it("looks again without hidden tabs when Fabric finds a view of one", async () => {
    // Two tabs over the same area: Home (shown) then Shop (mounted, inactive), drawn after it.
    const box = (x: number, y: number, width: number, height: number) => ({ getBoundingClientRect: () => ({ x, y, width, height }) });
    const host = (type: string, instance: any, props: any = {}, partial: Partial<Fiber> = {}) =>
      fiber({ tag: 5, type, memoizedProps: props, stateNode: { node: {}, canonical: { publicInstance: instance } }, ...partial } as any);
    const link = (parent: Fiber, ...children: Fiber[]) => {
      parent.child = children[0] ?? null;
      children.forEach((c, i) => {
        c.return = parent;
        c.sibling = children[i + 1] ?? null;
      });
    };
    const rootView = box(0, 0, 400, 800);
    const app = fiber({ tag: 0, type: function App() {} });
    const rootHost = host("RCTView", rootView);
    (rootView as any).__internalInstanceHandle = rootHost;
    const home = host("RNSScreen", box(0, 0, 400, 800), { activityState: 2 });
    const title = fiber({ tag: 0, type: { displayName: "Title" }, _debugOwner: app } as any);
    const titleText = host("RCTText", box(20, 100, 200, 40), {}, { _debugOwner: title } as any);
    const shop = host("RNSScreen", box(0, 0, 400, 800), { activityState: 0 });
    const price = host("RCTText", box(10, 90, 300, 60));
    // React Native's DebuggingOverlay: over the whole app, drawn last, takes no touches.
    const overlay = host("DebuggingOverlay", box(0, 0, 400, 800), { style: [{ position: "absolute" }, { pointerEvents: "none" }] });
    const rootFiber = fiber({ tag: 3 });
    link(rootFiber, app);
    link(app, rootHost);
    link(rootHost, home, shop, overlay);
    link(home, title);
    link(title, titleText);
    link(shop, price);
    const hook = {
      renderers: new Map([[1, { rendererConfig: {
        getInspectorDataForViewAtPoint: (_r: any, _x: number, _y: number, cb: (d: any) => void) =>
          cb({ hierarchy: [{ name: "Price" }], frame: { left: 10, top: 90, width: 300, height: 60 }, closestInstance: price }),
      } }]]),
      getFiberRoots: () => new Set([{ current: rootFiber }]),
    };
    expect(inHiddenScreen(price)).toBe(true);
    expect(inHiddenScreen(titleText)).toBe(false);
    const result = await inspectAt({ __REACT_DEVTOOLS_GLOBAL_HOOK__: hook }, 0.25, 0.15);
    expect(result.frame).toEqual({ x: 20, y: 100, width: 200, height: 40 });
    expect(result.items.map((i) => i.name)).toEqual(["RCTText", "Title", "App"]);
  });
});
