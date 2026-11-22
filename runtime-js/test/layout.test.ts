import { describe, expect, it } from "vitest";
import { compareLayouts, layoutSnapshot } from "../src/layout";

function node(partial: any) {
  return { tag: 5, type: "RCTView", stateNode: null, return: null, child: null, sibling: null, memoizedProps: {}, ...partial };
}
function link(parent: any, children: any[]) {
  parent.child = children[0] ?? null;
  children.forEach((c, i) => { c.return = parent; c.sibling = children[i + 1] ?? null; });
  return parent;
}
const text = (value: string, props: any = {}) => {
  const t = node({ type: "RCTText", memoizedProps: props });
  link(t, [node({ tag: 6, type: null, memoizedProps: value })]);
  return t;
};

/** A screen whose views report frames through Fabric; frames can be changed between snapshots. */
function screen(children: any[], frames: Map<any, number[]>, rootSize = [400, 800]) {
  const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: rootSize[0], height: rootSize[1] }) };
  const rootHost = node({ stateNode: rootView });
  const rootFiber = node({ tag: 3 });
  link(rootFiber, [rootHost]);
  link(rootHost, children);
  for (const [fiber] of frames) fiber.stateNode = { node: fiber, canonical: { publicInstance: null } };
  return {
    __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set([{ current: rootFiber }]) },
    nativeFabricUIManager: { getBoundingClientRect: (n: any) => frames.get(n) ?? null },
  };
}

describe("layout comparison", () => {
  it("finds text that does not grow, is cut to its line limit, clipped, overlapping or off screen", async () => {
    const body = text("Body text");
    const fixed = text("Fixed", { allowFontScaling: true });
    const oneLine = text("A long title", { numberOfLines: 1 });
    const card = node({ memoizedProps: { style: { overflow: "hidden" } } });
    const inCard = text("Card caption");
    link(card, [inCard]);
    const left = text("Left");
    const right = text("Right");
    const frames = new Map<any, number[]>([
      [body, [0, 0, 300, 20]], [fixed, [0, 45, 100, 12]], [oneLine, [0, 62, 300, 20]],
      [card, [0, 100, 200, 40]], [inCard, [0, 110, 150, 20]], [left, [0, 200, 100, 20]], [right, [150, 200, 100, 20]],
    ]);
    const global: any = screen([body, fixed, oneLine, card, left, right], frames);
    const before = await layoutSnapshot(global);
    // The largest text size: most text doubles; "Fixed" and the one-line title keep their height.
    frames.set(body, [0, 0, 300, 40]);
    frames.set(fixed, [0, 45, 100, 12]);
    frames.set(oneLine, [0, 62, 300, 20]);
    frames.set(inCard, [0, 110, 150, 45]); // runs out of the 40 high card
    frames.set(left, [0, 200, 260, 40]); // grows into "Right"
    frames.set(right, [150, 200, 300, 40]); // and past the screen edge
    const after = await layoutSnapshot(global);
    const issues = compareLayouts(global, before, after, { context: "At the largest text size", textSizeIncreased: true });
    const byText = (t: string) => issues.filter((i) => i.message.includes(`"${t}"`)).map((i) => i.rule).sort();
    expect(byText("Fixed")).toEqual(["text-not-scaling"]);
    expect(byText("A long title")).toEqual(["text-truncated"]);
    expect(byText("Card caption")).toEqual(["text-clipped"]);
    expect(byText("Right")).toEqual(["content-offscreen", "text-overlap"]);
    expect(issues.every((i) => i.message.startsWith("At the largest text size: "))).toBe(true);
  });

  it("reports an app that ignores the text size once", async () => {
    const a = text("One");
    const b = text("Two");
    const frames = new Map<any, number[]>([[a, [0, 0, 100, 20]], [b, [0, 30, 100, 20]]]);
    const global: any = screen([a, b], frames);
    const before = await layoutSnapshot(global);
    const issues = compareLayouts(global, before, await layoutSnapshot(global), { context: "At the largest text size", textSizeIncreased: true });
    expect(issues.map((i) => i.rule)).toEqual(["text-not-scaling"]);
    expect(issues[0].message).toContain("ignores the system text size");
  });

  it("does not report what was already the case before the change", async () => {
    const a = text("Wide label");
    const frames = new Map<any, number[]>([[a, [-10, 0, 500, 20]]]);
    const global: any = screen([a], frames);
    const before = await layoutSnapshot(global);
    const issues = compareLayouts(global, before, await layoutSnapshot(global), { context: "In landscape", textSizeIncreased: false });
    expect(issues).toEqual([]);
  });
  it("skips inactive tabs and text scrolled out of view, and does not treat scroll views as clipping", async () => {
    const host = node({ type: "RNSTabsHostIOS", memoizedProps: { navStateRequest: { selectedScreenKey: "home" } } });
    const home = node({ type: "RNSTabsScreenIOS", memoizedProps: { screenKey: "home" } });
    const explore = node({ type: "RNSTabsScreenIOS", memoizedProps: { screenKey: "explore" } });
    const scroll = node({ type: "RCTScrollView", memoizedProps: { style: { overflow: "hidden" } } });
    const visible = text("On home");
    const below = text("Below the fold");
    const hidden = text("On explore");
    link(host, [home, explore]);
    link(home, [scroll]);
    link(scroll, [visible, below]);
    link(explore, [hidden]);
    const frames = new Map<any, number[]>([[scroll, [0, 0, 400, 800]], [visible, [0, 700, 300, 20]], [below, [0, 1200, 300, 20]], [hidden, [0, 100, 300, 20]]]);
    const global: any = screen([host], frames);
    const before = await layoutSnapshot(global);
    expect(before.texts.map((t) => t.text)).toEqual(["On home"]);
    frames.set(visible, [0, 700, 300, 140]); // grows past the scroll view's bottom: it scrolls, not clipped
    const issues = compareLayouts(global, before, await layoutSnapshot(global), { context: "At the largest text size", textSizeIncreased: false });
    expect(issues).toEqual([]);
  });
});

describe("right-to-left and text spacing", () => {
  it("reports what is not mirrored and arrows that keep pointing the left-to-right way", async () => {
    const title = text("Orders");
    const thumb = text("Thumb");
    const arrow = text("→");
    const flippedBox = node({ memoizedProps: { style: { transform: [{ scaleX: -1 }] } } });
    const flippedArrow = text("→");
    link(flippedBox, [flippedArrow]);
    const frames = new Map<any, number[]>([[title, [16, 100, 120, 24]], [thumb, [16, 200, 40, 24]], [arrow, [360, 300, 20, 24]], [flippedBox, [16, 400, 20, 24]], [flippedArrow, [16, 400, 20, 24]]]);
    const g = screen([title, thumb, arrow, flippedBox], frames);
    const before = { ...(await layoutSnapshot(g)), rtl: false, session: "a" };
    // Right to left: the title and the arrow move to the mirrored place; the thumb stays (translateX).
    frames.set(title, [264, 100, 120, 24]);
    frames.set(arrow, [20, 300, 20, 24]);
    frames.set(flippedBox, [364, 400, 20, 24]);
    frames.set(flippedArrow, [364, 400, 20, 24]);
    const after = { ...(await layoutSnapshot(g)), rtl: true, session: "b" };
    const issues = compareLayouts(g, before, after, { context: "In right-to-left layout", textSizeIncreased: false, mirrored: true });
    expect(issues.filter((i) => i.rule === "rtl-not-mirrored").map((i) => i.message)).toEqual([expect.stringContaining("\"Thumb\" stays on the left")]);
    const arrows = issues.filter((i) => i.rule === "rtl-icon");
    expect(arrows).toHaveLength(1);
    expect(arrows[0].frame!.y).toBe(300);
  });

  it("adds the WCAG spacing to Text created through the JSX runtime, and takes it away", async () => {
    const { setTextSpacing, spacingFor } = await import("../src/conditions");
    expect(spacingFor([{ fontSize: 20 }, { lineHeight: 40 }])).toEqual({ lineHeight: 40, letterSpacing: 20 * 0.12 });
    function Text() {}
    const jsx = { jsx: (type: any, props: any) => ({ type, props }), jsxs: (type: any, props: any) => ({ type, props }) };
    const scheduled: any[] = [];
    const component = node({ tag: 0, type: function Screen() {} });
    const rootFiber = node({ tag: 3 });
    link(rootFiber, [component]);
    const modules = new Map<number, any>([
      [1, { verboseName: "node_modules/react-native/index.js", isInitialized: true, publicModule: { exports: { Text } } }],
      [3, { verboseName: "node_modules/react-native/Libraries/Text/Text.js", isInitialized: true, publicModule: { exports: { default: function OtherText() {} } } }],
      [2, { verboseName: "node_modules/react/jsx-runtime.js", isInitialized: true, publicModule: { exports: jsx } }],
    ]);
    const g: any = {
      __r: Object.assign(() => null, { getModules: () => modules }),
      __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, { scheduleUpdate: (f: any) => scheduled.push(f) }]]), getFiberRoots: () => new Set([{ current: rootFiber }]) },
    };
    // A Text on screen: its style is set on the fiber.
    const mounted = node({ tag: 0, type: Text, memoizedProps: { style: { fontSize: 20 } } });
    link(component, [mounted]);
    const overrides: any[] = [];
    g.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers.get(1).overrideProps = (f: any, path: string[], value: any) => overrides.push([f, path, value]);
    expect(setTextSpacing(g, true)).toEqual({ patched: 2, rerendered: 3 });
    expect(scheduled).toEqual([component, mounted]);
    expect(overrides).toEqual([[mounted, ["style"], [{ fontSize: 20 }, { lineHeight: 30, letterSpacing: 2.4 }]]]);
    expect(jsx.jsx(Text, { style: { fontSize: 10 } }).props.style).toEqual([{ fontSize: 10 }, { lineHeight: 15, letterSpacing: 1.2 }]);
    expect(jsx.jsx("View", { style: { fontSize: 10 } }).props.style).toEqual({ fontSize: 10 });
    setTextSpacing(g, false);
    expect(jsx.jsxs(Text, { style: { fontSize: 10 } }).props.style).toEqual({ fontSize: 10 });
    expect(overrides[1]).toEqual([mounted, ["style"], { fontSize: 20 }]);
  });
});

describe("text spacing", () => {
  it("reports text held to a fixed-height view that its spaced lines no longer fit", async () => {
    const box = node({ memoizedProps: { style: { height: 44, overflow: "hidden" } } });
    const note = text("Free delivery on orders over 50 euros, returns within 30 days.", { style: { fontSize: 16 } });
    link(box, [note]);
    const free = text("Monthly", { style: { fontSize: 16 } });
    const frames = new Map<any, number[]>([[box, [24, 100, 354, 44]], [note, [24, 100, 354, 38]], [free, [24, 200, 96, 19]]]);
    const g = screen([box, free], frames);
    const before = await layoutSnapshot(g);
    frames.set(note, [24, 100, 354, 44]);
    frames.set(free, [24, 200, 96, 24]);
    const after = await layoutSnapshot(g);
    const issues = compareLayouts(g, before, after, { context: "With increased text spacing", textSizeIncreased: false, spacing: true });
    expect(issues.map((i) => i.message)).toEqual([expect.stringContaining("\"Free delivery on orders over 50 euros, returns within 30 day\" is cut off with the larger spacing: its 2 lines need about 48 pt")]);
  });
});

describe("pseudo-localization", () => {
  it("accents and lengthens text, and leaves numbers alone", async () => {
    const { pseudo } = await import("../src/conditions");
    expect(pseudo("Save")).toBe("[Šåṽé·]");
    expect(pseudo("Continue to checkout")).toBe("[Çöñţîñûé ţö çĥéçķöûţ······]");
    expect(pseudo("42")).toBe("42");
  });
});

describe("archInfo", () => {
  it("tells what the app runs", async () => {
    const { archInfo } = await import("../src/conditions");
    const modules = new Map([[1, { verboseName: "node_modules/react-native/Libraries/Core/ReactNativeVersion.js", isInitialized: true, publicModule: { exports: { version: { major: 0, minor: 88, patch: 1, prerelease: null } } } }]]);
    const metro: any = () => undefined;
    metro.getModules = () => modules;
    expect(archInfo({ __r: metro, nativeFabricUIManager: {}, RN$Bridgeless: true })).toEqual({ fabric: true, turboModules: true, bridgeless: true, reactNative: "0.88.1" });
    expect(archInfo({ __r: metro, __fbBatchedBridge: {} })).toEqual({ fabric: false, turboModules: false, bridgeless: false, reactNative: "0.88.1" });
  });
});
