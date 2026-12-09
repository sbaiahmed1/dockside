import { describe, expect, it, vi } from "vitest";
import { createRuntime } from "../src/bridge";
import { componentDetails, componentFrame, componentTree, describeHooks, describeValue, editHookState, editProp, elementSites, fiberOf, idOf, ancestorAmong } from "../src/tree";

function node(partial: any) {
  return { tag: 0, type: null, stateNode: null, return: null, child: null, sibling: null, key: null, ...partial };
}

/** Links children to parents and siblings, like React does. */
function tree(parent: any, children: any[]) {
  parent.child = children[0] ?? null;
  children.forEach((child, i) => {
    child.return = parent;
    child.sibling = children[i + 1] ?? null;
  });
  return parent;
}

function hooks(...list: any[]) {
  list.forEach((h, i) => (h.next = list[i + 1] ?? null));
  return list[0] ?? null;
}

function app() {
  const view = { getBoundingClientRect: () => ({ x: 10, y: 20, width: 100, height: 40 }) };
  const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: 400, height: 800 }) };
  const setCount = vi.fn();
  const counterHooks = hooks(
    { memoizedState: 3, queue: { dispatch: setCount, lastRenderedReducer: { name: "basicStateReducer" } } },
    { memoizedState: { current: "ref-value" }, queue: null },
    { memoizedState: [42, [1]], queue: null },
    { memoizedState: { tag: 9, create: () => {}, deps: [] }, queue: null },
  );
  const hostView = node({ tag: 5, type: "View", stateNode: view, memoizedProps: { style: { flex: 1 } } });
  const text = node({ tag: 6 });
  const counter = node({ tag: 0, type: function Counter() {}, key: "c1", memoizedProps: { label: "Clicks", step: 1, onPress: function press() {} }, memoizedState: counterHooks });
  const provider = node({ tag: 10 }); // context provider: not shown, hands its children up
  const appFiber = node({ tag: 0, type: { displayName: "App" }, memoizedProps: {} });
  const rootHost = node({ tag: 5, type: "RCTView", stateNode: rootView });
  const rootFiber = node({ tag: 3 });
  tree(rootFiber, [rootHost]);
  tree(rootHost, [appFiber]);
  tree(appFiber, [provider]);
  tree(provider, [counter]);
  tree(counter, [hostView]);
  tree(hostView, [text]);
  const fiberRoot = { current: rootFiber };
  const renderer = { overrideProps: vi.fn(), overrideHookState: vi.fn() };
  const global: any = {
    __dockside: () => {},
    __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, renderer]]), getFiberRoots: () => new Set([fiberRoot]) },
  };
  return { global, counter, appFiber, hostView, renderer, rootFiber, fiberRoot };
}

describe("component tree", () => {
  it("lists components, folding in fibers that are not shown", () => {
    const { global } = app();
    const { roots } = componentTree(global, false);
    expect(roots.map((n) => n.name)).toEqual(["App"]);
    expect(roots[0].children.map((n) => [n.name, n.key])).toEqual([["Counter", "c1"]]);
    expect(roots[0].children[0].children).toEqual([]);
  });

  it("includes host views on request", () => {
    const { global } = app();
    const { roots } = componentTree(global, true);
    expect(roots[0].name).toBe("RCTView");
    const counter = roots[0].children[0].children[0];
    expect(counter.children.map((n) => [n.name, n.host])).toEqual([["View", true]]);
  });

  it("keeps an id across React's double-buffered fibers and resolves the committed one", () => {
    const { global, counter, rootFiber } = app();
    const id = idOf(counter as any);
    const workInProgress = node({ tag: 0, type: counter.type, alternate: counter });
    (counter as any).alternate = workInProgress;
    expect(idOf(workInProgress as any)).toBe(id);
    // The work-in-progress twin is not linked from the committed root, so the committed fiber wins,
    // even when the committed fiber's `return` points elsewhere (as after a skipped re-render).
    expect(fiberOf(global, id)).toBe(counter);
    (counter as any).return = node({ tag: 3 });
    expect(fiberOf(global, id)).toBe(counter);
    expect(rootFiber).toBeTruthy();
  });

  it("classifies hooks and marks state as editable", () => {
    const { counter } = app();
    const list = describeHooks(counter as any);
    expect(list.map((h) => [h.index, h.kind, h.value.preview, h.value.editable])).toEqual([
      [0, "State", "3", true],
      [1, "Ref", '"ref-value"', false],
      [2, "Memo", "42", false],
      [3, "Effect", '"deps: 0"', false],
    ]);
  });

  it("previews values with paths for editing", () => {
    const value = describeValue("style", { flex: 1, margin: [1, 2], onPress: () => {} }, ["style"], true);
    expect(value.preview).toBe("{flex, margin, onPress}");
    const [flex, margin, onPress] = value.children!;
    expect([flex.preview, flex.path, flex.editable]).toEqual(["1", ["style", "flex"], true]);
    expect(margin.children!.map((c) => c.path)).toEqual([["style", "margin", 0], ["style", "margin", 1]]);
    expect([onPress.kind, onPress.editable]).toEqual(["function", false]);
  });

  it("describes a component and edits props and hook state through the renderer", () => {
    const { global, counter, renderer } = app();
    const id = idOf(counter as any);
    const details = componentDetails(global, id)!;
    expect(details.name).toBe("Counter");
    expect(details.props.map((p) => [p.name, p.preview])).toEqual([
      ["label", '"Clicks"'],
      ["step", "1"],
      ["onPress", "ƒ press()"],
    ]);
    expect(details.definition).toBeNull(); // the fake View has no creation stack
    expect(editProp(global, id, ["label"], "Taps")).toBe(true);
    expect(renderer.overrideProps).toHaveBeenCalledWith(counter, ["label"], "Taps");
    expect(editHookState(global, id, 0, [], 7)).toBe(true);
    expect(renderer.overrideHookState).toHaveBeenCalledWith(counter, 0, [], 7);
  });

  it("locates a component's definition from the first element it renders", async () => {
    const { counter, hostView } = app();
    (hostView as any)._debugOwner = counter;
    (hostView as any)._debugStack = { stack: "Error\n    at Counter (http://localhost:8081/src/counter.bundle:12:5)" };
    const { definitionSite } = await import("../src/tree");
    expect(definitionSite(counter as any)?.stack).toContain("counter.bundle:12:5");
  });

  it("frames a component by its views, relative to the root", () => {
    const { global, counter } = app();
    const result = componentFrame(global, idOf(counter as any))!;
    expect(result.frame).toEqual({ x: 10, y: 20, width: 100, height: 40 });
    expect(result.root).toEqual({ width: 400, height: 800 });
  });

  it("measures views that have no public instance yet through Fabric", () => {
    const { global, counter, hostView } = app();
    (hostView as any).stateNode = { node: { tag: "shadow" }, canonical: { publicInstance: null } };
    global.nativeFabricUIManager = { getBoundingClientRect: (node: any) => (node.tag === "shadow" ? [40, 588, 322, 28] : null) };
    expect(componentFrame(global, idOf(counter as any))!.frame).toEqual({ x: 40, y: 588, width: 322, height: 28 });
  });

  it("notifies the IDE after commits while watched", async () => {
    vi.useFakeTimers();
    const messages: any[] = [];
    const { global } = app();
    global.__dockside = (m: string) => messages.push(JSON.parse(m));
    const original = vi.fn();
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot = original;
    const runtime = createRuntime(global);
    const { installTree } = await import("../src/tree");
    installTree(runtime, global);
    expect(runtime.call("watchTree", true)).toBe(true);
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, {});
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.onCommitFiberRoot(1, {});
    vi.advanceTimersByTime(500);
    expect(original).toHaveBeenCalledTimes(2);
    expect(messages.filter((m) => m.type === "treeChanged")).toHaveLength(1);
    vi.useRealTimers();
  });
});

describe("element sites", () => {
  it("lists components and views with where their JSX was created", () => {
    const { global, counter, hostView } = app();
    counter._debugStack = { stack: "Error: react-stack-top-frame\n    at jsxDEV (http://x/bundle:1:1)\n    at App (http://x/bundle:120:14)" };
    hostView._debugSource = { fileName: "/app/Counter.tsx", lineNumber: 7, columnNumber: 4 };
    const sites = elementSites(global);
    const byName = Object.fromEntries(sites.map((s) => [s.name, s]));
    expect(byName.Counter.stack).toContain("at App (http://x/bundle:120:14)");
    expect(byName.Counter.host).toBe(false);
    expect(byName.View.source).toEqual({ file: "/app/Counter.tsx", line: 7, column: 4 });
    expect(byName.View.id).toBe(idOf(hostView));
    // Fibers without a creation site (the root view, App here) are left out.
    expect(byName.App).toBeUndefined();
  });

  it("leaves out what a screen kept mounted but not shown holds", () => {
    const { global, counter, hostView } = app();
    hostView._debugSource = { fileName: "/app/Counter.tsx", lineNumber: 7, columnNumber: 4 };
    expect(elementSites(global).some((s) => s.name === "View")).toBe(true);
    // The counter now sits in an inactive tab screen (react-native-screens' RNSScreen, activityState 0).
    const screen: any = { tag: 5, type: "RNSScreen", memoizedProps: { activityState: 0 }, return: counter.return, child: counter, sibling: counter.sibling };
    const parent: any = counter.return;
    if (parent.child === counter) parent.child = screen;
    else {
      let c = parent.child;
      while (c.sibling !== counter) c = c.sibling;
      c.sibling = screen;
    }
    counter.return = screen;
    counter.sibling = null;
    const names = elementSites(global).map((s) => s.name);
    expect(names).not.toContain("View");
    expect(names).not.toContain("Counter");
  });
});

describe("ancestorAmong", () => {
  it("finds the candidate that contains an element", () => {
    const { global, counter, hostView, appFiber } = app();
    const view = idOf(hostView);
    componentTree(global, true);
    expect(ancestorAmong(global, view, [idOf(counter)])).toBe(idOf(counter));
    expect(ancestorAmong(global, view, [view])).toBe(view);
    expect(ancestorAmong(global, idOf(counter), [view])).toBeNull();
    expect(ancestorAmong(global, view, [idOf(appFiber), idOf(counter)])).toBe(idOf(counter));
  });
});
