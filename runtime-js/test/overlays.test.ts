import { afterEach, describe, expect, it } from "vitest";
import { animationClock, CLOCK_WORKLET, edges, gestureKinds, grow, layoutOverlay, touchAreas } from "../src/overlays";
import { idOf } from "../src/tree";

function node(partial: any) {
  return { tag: 5, type: "RCTView", stateNode: null, return: null, child: null, sibling: null, memoizedProps: {}, ...partial };
}
function link(parent: any, children: any[]) {
  parent.child = children[0] ?? null;
  children.forEach((c, i) => { c.return = parent; c.sibling = children[i + 1] ?? null; });
  return parent;
}
function screen(children: any[], frames: Map<any, number[]>) {
  const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: 400, height: 800 }) };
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

describe("box model", () => {
  it("resolves sides, axes and shorthands, percentages of the parent's width, and auto", () => {
    expect(edges({ padding: 8, paddingHorizontal: 12, paddingTop: 2 }, "padding", 300)).toEqual({ top: 2, bottom: 8, left: 12, right: 12 });
    expect(edges({ marginVertical: "10%", marginLeft: "auto" }, "margin", 300)).toEqual({ top: 30, bottom: 30, left: null, right: 0 });
    expect(edges({ borderWidth: 1, borderTopWidth: 3 }, "border", null)).toEqual({ top: 3, bottom: 1, left: 1, right: 1 });
    expect(edges({ paddingStart: 4, paddingEnd: 6 }, "padding", null)).toEqual({ top: 0, bottom: 0, left: 4, right: 6 });
    expect(edges({ paddingStart: 4, paddingEnd: 6 }, "padding", null, true)).toEqual({ top: 0, bottom: 0, left: 6, right: 4 });
  });

  it("lists the screen's frames and the focused view's box model with its flex layout", () => {
    const card = node({ memoizedProps: { style: [{ padding: 12, margin: 8 }, { flexDirection: "row", gap: 10, borderWidth: 1 }] } });
    const a = node({});
    const b = node({});
    link(card, [a, b]);
    const hidden = node({});
    const frames = new Map<any, number[]>([[card, [8, 8, 300, 100]], [a, [21, 21, 50, 50]], [b, [81, 21, 50, 50]], [hidden, [0, 900, 10, 10]]]);
    const g: any = screen([card, hidden], frames);
    const overlay = layoutOverlay(g, idOf(card as any));
    expect(overlay.root).toEqual({ width: 400, height: 800 });
    // The root view, the card and its two children; the view below the screen is left out.
    expect(overlay.boxes.map((b) => b.frame.y)).toEqual([0, 8, 21, 21]);
    expect(overlay.boxes.map((b) => b.depth)).toEqual([0, 1, 2, 2]);
    const focus = overlay.focus!;
    expect(focus.padding).toEqual({ top: 12, right: 12, bottom: 12, left: 12 });
    expect(focus.margin.top).toBe(8);
    expect(focus.border.left).toBe(1);
    expect(focus.flex).toMatchObject({ direction: "row", gap: 10, align: "stretch" });
    expect(focus.children).toHaveLength(2);
    expect(focus.parent).toEqual({ x: 0, y: 0, width: 400, height: 800 });
  });
});

describe("touch areas", () => {
  it("grows frames by hitSlop in every form", () => {
    const f = { x: 100, y: 100, width: 20, height: 20 };
    expect(grow(f, 10)).toEqual({ x: 90, y: 90, width: 40, height: 40 });
    expect(grow(f, { top: 5, bottom: 15 })).toEqual({ x: 100, y: 95, width: 20, height: 40 });
    expect(grow(f, { horizontal: 4, vertical: -2 })).toEqual({ x: 96, y: 102, width: 28, height: 16 });
    expect(grow(f, { left: 0, width: 50 })).toEqual({ x: 100, y: 100, width: 50, height: 20 });
    expect(grow(f, undefined)).toBe(f);
  });

  it("reads Gesture Handler 2 objects, 3 hook results and compositions", () => {
    expect(gestureKinds({ handlerName: "PanGestureHandler", config: { hitSlop: 10 } })).toEqual([{ kind: "Pan", enabled: true, hitSlop: 10 }]);
    expect(gestureKinds({ type: "TapGestureHandler", config: { enabled: false } })).toEqual([{ kind: "Tap", enabled: false, hitSlop: undefined }]);
    const composed = { type: "SimultaneousGesture", gestures: [{ type: "PinchGestureHandler", config: {} }, { handlerName: "RotationGestureHandler", config: {} }] };
    expect(gestureKinds(composed).map((g) => g.kind)).toEqual(["Pinch", "Rotation"]);
  });

  it("finds gesture detectors, old handler components and touchables, with their hitSlop", () => {
    const detector = node({ tag: 0, type: { name: "GestureDetector" }, memoizedProps: { gesture: { type: "PanGestureHandler", config: { hitSlop: 20 } } } });
    const detectorView = node({ type: "RNGestureHandlerDetector" });
    const box = node({});
    link(detectorView, [box]);
    link(detector, [detectorView]);
    // React Native 0.88: Pressable renders <View>, a component that renders the native view.
    const screenComponent = node({ tag: 0, type: { name: "Checkout" } });
    const pressable = node({ tag: 0, type: { name: "Pressable" }, _debugOwner: screenComponent });
    const viewComponent = node({ tag: 0, type: { name: "View" }, _debugOwner: pressable });
    const pressView = node({ memoizedProps: { onResponderGrant: () => {}, hitSlop: { top: 10, bottom: 10 } }, _debugOwner: viewComponent });
    link(viewComponent, [pressView]);
    link(pressable, [viewComponent]);
    const off = node({ tag: 0, type: { name: "TouchableOpacity" } });
    const offView = node({ memoizedProps: { onResponderGrant: () => {}, accessibilityState: { disabled: true } }, _debugOwner: off });
    link(off, [offView]);
    const legacy = node({ tag: 1, type: { name: "TapGestureHandler" }, memoizedProps: { enabled: false } });
    const legacyView = node({});
    link(legacy, [legacyView]);
    // The detector's own view has no size: the area is its child's.
    const frames = new Map<any, number[]>([
      [detectorView, [0, 0, 0, 0]], [box, [50, 50, 100, 100]], [pressView, [50, 300, 120, 30]], [offView, [50, 400, 80, 30]], [legacyView, [200, 500, 40, 40]],
    ]);
    const g: any = screen([detector, pressable, off, legacy], frames);
    const areas = touchAreas(g);
    expect(areas.map((a) => [a.kind, a.source, a.enabled])).toEqual([
      ["Pan", "gesture-handler", true],
      ["Pressable", "react-native", true],
      ["TouchableOpacity", "react-native", false],
      ["Tap", "gesture-handler", false],
    ]);
    expect(areas[0].hit).toEqual({ x: 30, y: 30, width: 140, height: 140 });
    expect(areas[1].hit).toEqual({ x: 50, y: 290, width: 120, height: 50 });
    expect(areas[1].name).toBe("Checkout");
  });
});

describe("animation clock", () => {
  const g: any = globalThis;
  afterEach(() => {
    delete g.__docksideClock;
    delete g.__nativeRequestAnimationFrame;
    delete g._getAnimationTimestamp;
  });

  /** A UI runtime: frames are requested and later delivered with a time; the clock is the test's. */
  function uiRuntime() {
    let now = 1000;
    const pending: Array<(t: number) => void> = [];
    g._getAnimationTimestamp = () => now;
    g.__nativeRequestAnimationFrame = (cb: (t: number) => void) => pending.push(cb);
    const app: any = {
      __r: Object.assign(() => null, {
        getModules: () => new Map([[1, { verboseName: "node_modules/react-native-worklets/lib/module/index.js", isInitialized: true, publicModule: { exports: {
          // eslint-disable-next-line no-eval
          runOnUISync: (w: any, ...args: any[]) => (0, eval)(w.__initData.code)(...args),
        } } }]]),
      }),
    };
    return {
      app,
      advance(ms: number) { now += ms; },
      /** Delivers the next frame and returns the time the animations saw. */
      frame(): number {
        let seen = NaN;
        const cb = pending.shift()!;
        g.__nativeRequestAnimationFrame((t: number) => { seen = t; });
        cb(now);
        pending.shift()!(now);
        return seen;
      },
    };
  }

  it("runs Reanimated's time slower, stops it, and steps it one frame", () => {
    const ui = uiRuntime();
    // A frame loop is already running when the clock is installed (it re-requests every frame).
    g.__nativeRequestAnimationFrame(() => {});
    expect(animationClock(ui.app, { speed: 0.25 })).toMatchObject({ speed: 0.25 });
    ui.advance(400);
    expect(g._getAnimationTimestamp()).toBe(1100);
    ui.advance(400);
    expect(ui.frame()).toBe(1200);
    animationClock(ui.app, { speed: 1, paused: true });
    ui.advance(1000);
    expect(g._getAnimationTimestamp()).toBe(1200);
    const stepped = animationClock(ui.app, { stepMs: 1000 / 60 }) as any;
    expect(stepped.time).toBeCloseTo(1216.67, 1);
    animationClock(ui.app, { speed: 1, paused: false });
    ui.advance(100);
    expect(g._getAnimationTimestamp()).toBeCloseTo(1316.67, 1);
  });

  it("says when the app has no Reanimated", () => {
    expect(animationClock({ __r: Object.assign(() => null, { getModules: () => new Map() }) }, { speed: 0.5 })).toEqual({ error: "This app does not use Reanimated." });
  });

  it("is a function expression the UI runtime can evaluate", () => {
    // eslint-disable-next-line no-eval
    expect(typeof (0, eval)(CLOCK_WORKLET)).toBe("function");
  });
});
