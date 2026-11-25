import { describe, expect, it } from "vitest";
import { inspectAt, rootHostInstance } from "../src/inspector";
import type { Fiber } from "../src/fiber";

function fiber(partial: Partial<Fiber>): Fiber {
  return { tag: 0, type: null, stateNode: null, return: null, child: null, sibling: null, ...partial } as Fiber;
}

function fakeApp() {
  const rootView = { getBoundingClientRect: () => ({ width: 400, height: 800 }) };
  const app = fiber({ tag: 0, type: function App() {}, _debugStack: { stack: "Error\n    at App (http://localhost:8081/index.bundle:10:5)" } });
  const button = fiber({
    tag: 0,
    type: { displayName: "PrimaryButton" },
    _debugOwner: app,
    _debugStack: { stack: "Error\n    at Home (http://localhost:8081/index.bundle:42:7)" },
  });
  const text = fiber({ tag: 5, type: "RCTText", _debugOwner: button, _debugSource: { fileName: "/app/Button.tsx", lineNumber: 12 } });
  const host = fiber({ tag: 5, type: "RCTView", stateNode: { canonical: { publicInstance: rootView } } });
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

  it("returns nothing without a DevTools hook", async () => {
    const result = await inspectAt({}, 0.5, 0.5);
    expect(result.items).toEqual([]);
  });
});
