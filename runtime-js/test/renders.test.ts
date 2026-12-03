import { describe, expect, it, vi } from "vitest";
import { createRuntime } from "../src/bridge";
import { didRender, installRenders, renderedComponents } from "../src/renders";

function node(partial: any) {
  return { tag: 0, type: null, stateNode: null, return: null, child: null, sibling: null, ...partial };
}

describe("render outlines", () => {
  it("detects rendered composite fibers", () => {
    const props = {};
    const unchanged = node({ tag: 0, memoizedProps: props, alternate: { memoizedProps: props } });
    const changed = node({ tag: 0, memoizedProps: { a: 1 }, alternate: { memoizedProps: { a: 0 } } });
    const mounted = node({ tag: 1, memoizedProps: {} });
    const host = node({ tag: 5 });
    unchanged.sibling = changed;
    changed.child = host;
    host.sibling = mounted;
    const root = node({ tag: 3, child: unchanged });
    expect(didRender(unchanged)).toBe(false);
    expect(renderedComponents(root as any)).toEqual([changed, mounted]);
  });

  it("reports measured boxes with render counts after a commit", async () => {
    vi.useFakeTimers();
    const messages: any[] = [];
    const view = { getBoundingClientRect: () => ({ x: 5, y: 10, width: 50, height: 20 }) };
    const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: 400, height: 800 }) };
    const host = node({ tag: 5, stateNode: view });
    const component = node({ tag: 0, type: { displayName: "Counter" }, memoizedProps: {}, child: host });
    const rootHost = node({ tag: 5, stateNode: rootView, child: component });
    const rootFiber = node({ tag: 3, child: rootHost });
    const fiberRoot = { current: rootFiber };
    const original = vi.fn();
    const global: any = {
      __dockside: (m: string) => messages.push(JSON.parse(m)),
      __REACT_DEVTOOLS_GLOBAL_HOOK__: {
        renderers: new Map([[1, {}]]),
        getFiberRoots: () => new Set([fiberRoot]),
        onCommitFiberRoot: original,
      },
    };
    const runtime = createRuntime(global);
    installRenders(runtime, global);
    expect(runtime.call("setRenderOutlines", true)).toBe(true);
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, fiberRoot);
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, fiberRoot);
    expect(original).toHaveBeenCalledTimes(2);
    vi.advanceTimersByTime(200);
    const renders = messages.filter((m) => m.type === "renders");
    expect(renders).toHaveLength(1);
    expect(renders[0].payload.root).toEqual({ width: 400, height: 800 });
    expect(renders[0].payload.items).toEqual([{ box: { x: 5, y: 10, width: 50, height: 20 }, name: "Counter", count: 2 }]);
    vi.useRealTimers();
  });

  it("counts renders per instance, not per component name", async () => {
    vi.useFakeTimers();
    const messages: any[] = [];
    const box = (y: number) => ({ getBoundingClientRect: () => ({ x: 0, y, width: 100, height: 20 }) });
    // Three rows of the same component, each rendering once.
    const rows = [0, 1, 2].map((i) => node({ tag: 0, type: { displayName: "Row" }, memoizedProps: {}, child: node({ tag: 5, stateNode: box(i * 30) }) }));
    rows[0].sibling = rows[1];
    rows[1].sibling = rows[2];
    const rootHost = node({ tag: 5, stateNode: box(0), child: rows[0] });
    const fiberRoot = { current: node({ tag: 3, child: rootHost }) };
    const global: any = {
      __dockside: (m: string) => messages.push(JSON.parse(m)),
      __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set([fiberRoot]), onCommitFiberRoot: () => {} },
    };
    const runtime = createRuntime(global);
    installRenders(runtime, global);
    runtime.call("setRenderOutlines", true);
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, fiberRoot);
    vi.advanceTimersByTime(200);
    let items = messages.filter((m) => m.type === "renders").flatMap((m) => m.payload.items);
    expect(items.map((i: any) => `${i.name}×${i.count}`)).toEqual(["Row×1", "Row×1", "Row×1"]);

    // The second row renders again, as its new fiber (React's alternate of the first).
    const again = node({ tag: 0, type: { displayName: "Row" }, memoizedProps: { changed: true }, alternate: rows[1], child: node({ tag: 5, stateNode: box(30) }) });
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, { current: node({ tag: 3, child: node({ tag: 5, stateNode: box(0), child: again }) }) });
    vi.advanceTimersByTime(200);
    items = messages.filter((m) => m.type === "renders").slice(-1).flatMap((m) => m.payload.items);
    expect(items.map((i: any) => `${i.name}×${i.count}`)).toEqual(["Row×2"]);
    vi.useRealTimers();
  });
});
