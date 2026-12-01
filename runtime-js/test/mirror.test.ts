import { describe, expect, it } from "vitest";
import { candidatesFor, hookPresses, pathOf, pressOf, resolve, scrollLike, stableKey, testIdOf, textOf } from "../src/mirror";

function testIdRef(f: any) {
  const t = testIdOf(f)!;
  return { testID: t.id, testIDDepth: t.depth, testIDOrdinal: 0 };
}

type F = any;

/** A fiber tree from a nested description: [name, key?, children], host views as lowercase names. */
function tree(spec: any): { global: any; byName: (name: string, nth?: number) => F } {
  const all: F[] = [];
  function build(node: any, parent: F | null): F {
    if (typeof node === "string") {
      // A string is a text view's text.
      const t: F = { tag: 6, type: null, key: null, return: parent, child: null, sibling: null, stateNode: null, memoizedProps: node };
      all.push(t);
      return t;
    }
    const [name, key, children = []] = node;
    const host = name[0] === name[0].toLowerCase();
    const f: F = { tag: host ? 5 : 0, type: host ? name : { displayName: name }, key: key ?? null, return: parent, child: null, sibling: null, stateNode: null, memoizedProps: {} };
    all.push(f);
    let previous: F | null = null;
    for (const c of children) {
      const child = build(c, f);
      if (previous) previous.sibling = child;
      else f.child = child;
      previous = child;
    }
    return f;
  }
  const root = { tag: 3, child: null as F, return: null, sibling: null };
  root.child = build(spec, root);
  const hook = { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set([{ current: root }]) };
  return {
    global: { __REACT_DEVTOOLS_GLOBAL_HOOK__: hook },
    byName: (name, nth = 0) => all.filter((f) => f.type?.displayName === name || f.type === name)[nth],
  };
}

const row = (key: string) => ["CellRenderer", key, [["ProductCard", null, [["Pressable", null, [["view"]]], ["Heart", null, [["Pressable", null, [["view"]]]]]]]]];

describe("mirror paths", () => {
  it("names an element by its components and keys, leaving host views out", () => {
    const app = tree(["App", null, [["view", null, [["FlatList", null, [row("16"), row("17")]]]]]]);
    const press = app.byName("Pressable", 2); // the second row's card
    expect(pathOf(press)).toEqual(["App", "FlatList", "CellRenderer#17", "ProductCard", "Pressable"]);
  });

  it("finds the same element on the other platform despite extra wrappers", () => {
    const ios = tree(["App", null, [["FlatList", null, [row("16"), row("17")]]]]);
    const android = tree(["App", null, [["SafeAreaWrapper", null, [["view", null, [["FlatList", null, [row("16"), row("17")]]]]]]]]);
    const ref = { path: pathOf(ios.byName("Pressable", 3)), ordinal: 0 }; // row 17's heart
    expect(resolve(android.global, ref)).toBe(android.byName("Pressable", 3));
  });

  it("tells apart same-path elements by their order", () => {
    const a = tree(["App", null, [["Toolbar", null, [["Button"], ["Button"], ["Button"]]]]]);
    const b = tree(["App", null, [["Toolbar", null, [["Button"], ["Button"], ["Button"]]]]]);
    expect(resolve(b.global, { path: ["App", "Toolbar", "Button"], ordinal: 2 })).toBe(b.byName("Button", 2));
  });

  it("tells apart look-alikes by their text when their order differs between platforms", () => {
    // Five accordions of the same component; the other platform wraps them differently and has one
    // more look-alike in front, so "the fifth" would open the wrong one.
    const section = (title: string) => ["Collapsible", null, [["Pressable", null, [["text", null, [title]]]]]];
    const titles = ["File-based routing", "Android, iOS, and web support", "Images", "Light and dark mode", "Animations"];
    const ios = tree(["App", null, [["Explore", null, titles.map(section)]]]);
    const android = tree(["App", null, [["Explore", null, [["Wrapper", null, [section("Platform note"), ...titles.map(section)]]]]]]);
    const iosAnimations = ios.byName("Pressable", 4);
    const ref = { path: pathOf(iosAnimations), ordinal: 4, text: textOf(iosAnimations), textOrdinal: 0 };
    expect(ref.text).toBe("Animations");
    expect(resolve(android.global, ref)).toBe(android.byName("Pressable", 5));
  });

  it("falls back to the order when the text differs (a counter)", () => {
    const a = tree(["App", null, [["Toolbar", null, [["Button", null, [["text", null, ["1"]]]], ["Button", null, [["text", null, ["7"]]]]]]]]);
    expect(resolve(a.global, { path: ["App", "Toolbar", "Button"], ordinal: 1, text: "8", textOrdinal: 0 })).toBe(a.byName("Button", 1));
  });

  it("goes by the developer's testID first", () => {
    const button = (id: string) => ["Row", null, [["Pressable", null, [["text", null, ["Delete"]]]]]];
    const a = tree(["App", null, [["List", null, [button("a"), button("b"), button("c")]]]]);
    a.byName("Row", 0).memoizedProps = { testID: "row-a" };
    a.byName("Row", 2).memoizedProps = { testID: "row-c" };
    // The other device lists them in another order.
    const b = tree(["App", null, [["List", null, [button("c"), button("a"), button("b")]]]]);
    b.byName("Row", 0).memoizedProps = { testID: "row-c" };
    b.byName("Row", 1).memoizedProps = { testID: "row-a" };
    const ref = { path: pathOf(a.byName("Pressable", 2)), ordinal: 2, text: "Delete", textOrdinal: 2, ...testIdRef(a.byName("Pressable", 2)) };
    expect(ref.testID).toBe("row-c");
    expect(ref.testIDDepth).toBe(1);
    expect(resolve(b.global, ref)).toBe(b.byName("Pressable", 0));
  });

  it("lists every look-alike for the caller to tell apart", () => {
    const section = (title: string) => ["Collapsible", null, [["Pressable", null, [["text", null, [title]]]]]];
    const a = tree(["App", null, [["Explore", null, [section("One"), section("Two"), section("Three")]]]]);
    const { list, pick } = candidatesFor(a.global, { path: ["App", "Explore", "Collapsible", "Pressable"], ordinal: 1 }, true);
    expect(list).toHaveLength(3);
    expect(pick).toBe(a.byName("Pressable", 1));
  });

  it("does not guess when little of the path matches", () => {
    const b = tree(["Other", null, [["Pressable"]]]);
    expect(resolve(b.global, { path: ["App", "Shop", "Cart", "Pressable"], ordinal: 0 })).toBeNull();
  });
});

describe("mirror keys", () => {
  it("drops React Navigation's random part of screen keys", () => {
    expect(stableKey("shop-Xk3_9aQ2bC4dE5fG6hI7j")).toBe("shop");
    expect(stableKey("16")).toBe("16");
  });
});

describe("mirror scrolling", () => {
  it("lines up the same row at the same distance from the top", async () => {
    // A scroll view (class with scrollTo) > host view > content host > rows.
    const app = tree(["App", null, [["ScrollView", null, [["view", null, [["content", null, [["Row", "a", [["view"]]], ["Row", "b", [["view"]]]]]]]]]]]);
    const scroll = app.byName("ScrollView");
    let scrolledTo: any = null;
    scroll.tag = 1;
    scroll.stateNode = { scrollTo: (o: any) => (scrolledTo = o), getScrollResponder: () => null };
    const boxes = new Map<any, any>([
      [app.byName("view", 0), [0, 100, 400, 600]], // the scroll view
      [app.byName("content"), [0, -400, 400, 2000]], // scrolled 500 down
      [app.byName("view", 1), [0, -400, 400, 300]], // row a
      [app.byName("view", 2), [0, 800, 400, 300]], // row b: 1200 into the content
    ]);
    for (const [f, r] of boxes) f.stateNode = { node: {}, canonical: { publicInstance: { getBoundingClientRect: () => ({ x: r[0], y: r[1], width: r[2], height: r[3] }) } } };
    const ok = await scrollLike(app.global, {
      ref: { path: ["App", "ScrollView"], ordinal: 0 },
      horizontal: false,
      offset: 999,
      anchor: { ref: { path: ["App", "ScrollView", "Row#b"], ordinal: 0 }, delta: 40 },
    });
    expect(ok).toBe(true);
    // Row b starts 1200 into the content; 40 below the top means an offset of 1160.
    expect(scrolledTo).toEqual({ x: 0, y: 1160, animated: false });
  });
});

describe("mirror presses", () => {
  /** A stand-in for React Native's Pressability: calls onPress on release, onLongPress when held. */
  class Pressability {
    _config: any;
    constructor(config: any) {
      this._config = config;
    }
    _performTransitionSideEffects(_prev: string, _next: string, signal: string, event: any) {
      if (signal === "RESPONDER_RELEASE") this._config.onPress?.(event);
      if (signal === "LONG_PRESS_DETECTED") this._config.onLongPress?.(event);
    }
  }
  const metro = (exports: any) => ({
    getModules: () => new Map([[1, { isInitialized: true, verboseName: "node_modules/react-native/Libraries/Pressability/Pressability.js", publicModule: { exports: { default: exports } } }]]),
  });

  it("reports a press before the app's handler runs, and leaves the instance as it was", () => {
    const global: any = { __r: metro(Pressability) };
    const order: string[] = [];
    expect(hookPresses(global, (kind) => order.push(`report ${kind}`))).toBe(true);
    const config = { onPress: () => order.push("onPress"), onLongPress: () => order.push("onLongPress") };
    const p = new Pressability(config);
    p._performTransitionSideEffects("RESPONDER_ACTIVE_PRESS_IN", "NOT_RESPONDER", "RESPONDER_RELEASE", {});
    p._performTransitionSideEffects("RESPONDER_ACTIVE_PRESS_IN", "RESPONDER_ACTIVE_LONG_PRESS_IN", "LONG_PRESS_DETECTED", {});
    p._performTransitionSideEffects("NOT_RESPONDER", "RESPONDER_INACTIVE_PRESS_IN", "RESPONDER_GRANT", {});
    expect(order).toEqual(["report press", "onPress", "report longPress", "onLongPress"]);
    expect(p._config).toBe(config);
    // Hooking again only swaps the reporter.
    const again: string[] = [];
    expect(hookPresses(global, (kind) => again.push(kind))).toBe(true);
    p._performTransitionSideEffects("RESPONDER_ACTIVE_PRESS_IN", "NOT_RESPONDER", "RESPONDER_RELEASE", {});
    expect(again).toEqual(["press"]);
  });

  it("is not there without Metro's module registry", () => {
    expect(hookPresses({}, () => {})).toBe(false);
  });

  it("describes the pressed element from the press event's view", () => {
    const section = (title: string) => ["Collapsible", null, [["Pressable", null, [["view", null, [["text", null, [title]]]]]]]];
    const app = tree(["App", null, [["Explore", null, [section("Images"), section("Animations")]]]]);
    const pressable = app.byName("Pressable", 1);
    pressable.memoizedProps = { onPress: () => {} };
    const view = app.byName("view", 1);
    view.memoizedProps = { onResponderRelease: () => {} };
    view.stateNode = { canonical: { publicInstance: { __internalInstanceHandle: view, getBoundingClientRect: () => ({ x: 0, y: 100, width: 300, height: 40 }) } } };
    const described: any = pressOf({}, { currentTarget: view.stateNode.canonical.publicInstance, nativeEvent: { pageX: 150, pageY: 110 } });
    expect(described.name).toBe("Pressable");
    expect(described.ref.text).toBe("Animations");
    expect(described.at).toEqual({ x: 0.5, y: 0.25 });
    expect(described.pressability).toBe(true);
  });
});

describe("mirror naming", () => {
  it("names the developer's component, not what it renders on this platform", () => {
    // React Native's Button: a TouchableOpacity on iOS, handed the Button's own onPress.
    const app = tree(["App", null, [["Button", null, [["TouchableOpacity", null, [["View", null, [["view", null, [["text", null, ["click me"]]]]]]]]]]]]);
    const onPress = () => {};
    app.byName("Button").memoizedProps = { onPress, title: "click me" };
    app.byName("TouchableOpacity").memoizedProps = { onPress };
    app.byName("View").memoizedProps = { accessible: true };
    const host = app.byName("view");
    host.memoizedProps = { onResponderRelease: () => {} };
    host.stateNode = { canonical: { publicInstance: { __internalInstanceHandle: host, getBoundingClientRect: () => ({ x: 10, y: 10, width: 100, height: 40 }) } } };
    const described: any = pressOf({}, { currentTarget: host.stateNode.canonical.publicInstance, nativeEvent: { pageX: 60, pageY: 30 } });
    expect(described.name).toBe("Button");
    expect(described.ref.path).toEqual(["App", "Button"]);
  });
});
