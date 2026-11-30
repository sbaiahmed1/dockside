import { flattenStyle, isDevOverlay, isInactiveScreen, ownership, selectedTabOf } from "./a11y";
import type { Runtime } from "./bridge";
import { type Box, creationSite, displayName, type Fiber, fiberRoots, firstHostFiber, HOST_COMPONENT, hostBox } from "./fiber";
import { rootHostInstance } from "./inspector";
import { fiberOf, idOf } from "./tree";

/**
 * What the device overlays draw: every view's frame and one view's box model (Layout overlay), the
 * areas that answer touches (Touch Areas), and the clock of Reanimated's animations (slow motion,
 * pause and frame stepping).
 */

type AnyFiber = Fiber & { tag: number; memoizedProps?: any };

export interface Edges {
  top: number | null;
  right: number | null;
  bottom: number | null;
  left: number | null;
}

export interface LayoutBox {
  id: number;
  frame: Box;
  depth: number;
}

export interface BoxModel {
  id: number;
  /** The component that drew it and the native element (View, Text…). */
  name: string;
  element: string;
  frame: Box;
  margin: Edges;
  padding: Edges;
  border: Edges;
  /** How it lays out its children: only for views with children. */
  flex: { direction: string; justify: string; align: string; wrap: string; gap: number | null; rowGap: number | null; columnGap: number | null } | null;
  children: Box[];
  parent: Box | null;
}

export interface LayoutOverlay {
  root: { width: number; height: number } | null;
  boxes: LayoutBox[];
  focus: BoxModel | null;
}

function rootSize(global: any): { width: number; height: number } | null {
  try {
    const r = rootHostInstance(global)?.getBoundingClientRect?.();
    return r && r.width > 0 ? { width: r.width, height: r.height } : null;
  } catch {
    return null;
  }
}

/** The host fibers of the screen shown now (not inactive tabs or screens below it, nor LogBox). */
function visibleHosts(global: any, limit: number, each: (fiber: AnyFiber, depth: number) => boolean | void) {
  let count = 0;
  function visit(fiber: AnyFiber | null, depth: number, selectedTab: string | null) {
    for (let node = fiber; node && count < limit; node = node.sibling as AnyFiber | null) {
      if (isInactiveScreen(node, selectedTab) || isDevOverlay(node)) continue;
      const tab = selectedTabOf(node) ?? selectedTab;
      let below = depth;
      if (node.tag === HOST_COMPONENT) {
        count++;
        below = depth + 1;
        // false: do not go into it (e.g. a text's nested runs).
        if (each(node, depth) === false) continue;
      }
      visit(node.child as AnyFiber | null, below, tab);
    }
  }
  for (const r of fiberRoots(global)) visit(r.current?.child ?? null, 0, null);
}

/** "12" stays 12, "10%" is a share of the parent's width (as Yoga does for every side), "auto" is unknown. */
function length(value: any, parentWidth: number | null): number | null {
  if (typeof value === "number") return value;
  if (typeof value === "string") {
    const m = /^(-?\d+(?:\.\d+)?)%$/.exec(value.trim());
    if (m && parentWidth != null) return (parseFloat(m[1]) / 100) * parentWidth;
    const n = Number(value);
    if (value.trim() !== "" && Number.isFinite(n)) return n;
  }
  return null;
}

/** A side's value: the side itself wins over vertical/horizontal, which win over all sides. */
export function edges(style: Record<string, any>, prefix: "margin" | "padding" | "border", parentWidth: number | null, rtl = false): Edges {
  const suffix = prefix === "border" ? "Width" : "";
  const get = (side: string) => style[`${prefix}${side}${suffix}`];
  const all = style[prefix === "border" ? "borderWidth" : prefix];
  const vertical = prefix === "border" ? undefined : style[`${prefix}Vertical`];
  const horizontal = prefix === "border" ? undefined : style[`${prefix}Horizontal`];
  const start = get("Start");
  const end = get("End");
  // Not set: 0. Set to something without a length ("auto"): null.
  const pick = (...values: any[]) => {
    for (const v of values) if (v !== undefined && v !== null) return length(v, parentWidth);
    return 0;
  };
  const leftSide = rtl ? end : start;
  const rightSide = rtl ? start : end;
  return {
    top: pick(get("Top"), vertical, all),
    bottom: pick(get("Bottom"), vertical, all),
    left: pick(get("Left"), leftSide, horizontal, all),
    right: pick(get("Right"), rightSide, horizontal, all),
  };
}

function hostChildren(fiber: AnyFiber): AnyFiber[] {
  const out: AnyFiber[] = [];
  function visit(node: AnyFiber | null) {
    for (let n = node; n; n = n.sibling as AnyFiber | null) {
      if (n.tag === HOST_COMPONENT) out.push(n);
      else visit(n.child as AnyFiber | null);
    }
  }
  visit(fiber.child as AnyFiber | null);
  return out;
}

function hostParent(fiber: AnyFiber): AnyFiber | null {
  for (let p = fiber.return as AnyFiber | null; p; p = p.return as AnyFiber | null) if (p.tag === HOST_COMPONENT) return p;
  return null;
}

/** The closest component in the app (past React Native's View, Text… wrappers) that rendered this view. */
function ownerName(fiber: AnyFiber): string {
  return ownership(fiber).owners[0]?.name ?? displayName(fiber);
}

export function boxModel(global: any, id: number): BoxModel | null {
  const fiber = fiberOf(global, id) as AnyFiber | null;
  const host = fiber ? ((fiber.tag === HOST_COMPONENT ? fiber : firstHostFiber(fiber)) as AnyFiber | null) : null;
  if (!host) return null;
  const frame = hostBox(global, host);
  if (!frame) return null;
  const parent = hostParent(host);
  const parentFrame = parent ? hostBox(global, parent) : null;
  const style = flattenStyle(host.memoizedProps?.style);
  const kids = /Text$/.test(String(host.type)) ? [] : hostChildren(host);
  const children = kids.map((k) => hostBox(global, k)).filter((b): b is Box => !!b && b.width >= 0);
  const gap = (key: string) => length(style[key], null);
  return {
    id: idOf(host as any),
    name: ownerName(host),
    element: displayName(host).replace(/^RCT/, ""),
    frame,
    margin: edges(style, "margin", parentFrame?.width ?? null),
    padding: edges(style, "padding", parentFrame?.width ?? null),
    border: edges(style, "border", null),
    flex: children.length > 0
      ? {
          direction: style.flexDirection ?? "column",
          justify: style.justifyContent ?? "flex-start",
          align: style.alignItems ?? "stretch",
          wrap: style.flexWrap ?? "nowrap",
          gap: gap("gap"),
          rowGap: gap("rowGap"),
          columnGap: gap("columnGap"),
        }
      : null,
    children,
    parent: parentFrame,
  };
}

/** Every view's frame on the screen shown now, and the box model of one of them. */
export function layoutOverlay(global: any, focus: number | null, limit = 1500): LayoutOverlay {
  const root = rootSize(global);
  const boxes: LayoutBox[] = [];
  visibleHosts(global, limit, (fiber, depth) => {
    const frame = hostBox(global, fiber);
    if (!frame || frame.width <= 0 || frame.height <= 0) return;
    if (root && (frame.x >= root.width || frame.y >= root.height || frame.x + frame.width <= 0 || frame.y + frame.height <= 0)) return;
    boxes.push({ id: idOf(fiber as any), frame, depth });
    // A text's nested runs have no frame of their own.
    if (/Text$/.test(String(fiber.type))) return false;
  });
  return { root, boxes, focus: focus == null ? null : boxModel(global, focus) };
}

export interface TouchArea {
  id: number;
  /** The view that receives the touches, and the area that does (the view grown by hitSlop). */
  frame: Box;
  hit: Box;
  /** What answers: "Pan", "Tap + LongPress", "Pressable"… */
  kind: string;
  /** Gesture Handler or React Native's own touch handling. */
  source: "gesture-handler" | "react-native";
  enabled: boolean;
  name: string;
  stack?: string;
  sourceLocation?: { file: string; line: number; column: number };
}

/** hitSlop as React Native and Gesture Handler accept it: a number, sides, horizontal/vertical (Gesture Handler), width/height. */
export function grow(frame: Box, hitSlop: any): Box {
  if (hitSlop == null) return frame;
  if (typeof hitSlop === "number") return { x: frame.x - hitSlop, y: frame.y - hitSlop, width: frame.width + 2 * hitSlop, height: frame.height + 2 * hitSlop };
  if (typeof hitSlop !== "object") return frame;
  const num = (v: any) => (typeof v === "number" ? v : undefined);
  const left = num(hitSlop.left) ?? num(hitSlop.horizontal) ?? 0;
  const right = num(hitSlop.right) ?? num(hitSlop.horizontal) ?? 0;
  const top = num(hitSlop.top) ?? num(hitSlop.vertical) ?? 0;
  const bottom = num(hitSlop.bottom) ?? num(hitSlop.vertical) ?? 0;
  let box = { x: frame.x - left, y: frame.y - top, width: frame.width + left + right, height: frame.height + top + bottom };
  // Gesture Handler: width/height with one side set measure from that side.
  if (num(hitSlop.width) !== undefined) {
    const w = num(hitSlop.width)!;
    box = { ...box, x: num(hitSlop.right) !== undefined && num(hitSlop.left) === undefined ? box.x + box.width - w : box.x, width: w };
  }
  if (num(hitSlop.height) !== undefined) {
    const h = num(hitSlop.height)!;
    box = { ...box, y: num(hitSlop.bottom) !== undefined && num(hitSlop.top) === undefined ? box.y + box.height - h : box.y, height: h };
  }
  return box;
}

const HANDLER = /^(Pan|Tap|LongPress|Pinch|Rotation|Fling|NativeView|ForceTouch|Hover|Manual)GestureHandler$/;

/** The gestures of a GestureDetector's gesture (v2 objects, v3 hook results, compositions). */
export function gestureKinds(gesture: any, out: Array<{ kind: string; enabled: boolean; hitSlop: any }> = [], depth = 0): Array<{ kind: string; enabled: boolean; hitSlop: any }> {
  if (!gesture || typeof gesture !== "object" || depth > 8) return out;
  if (Array.isArray(gesture.gestures)) {
    for (const g of gesture.gestures) gestureKinds(g, out, depth + 1);
    return out;
  }
  const name: string = typeof gesture.handlerName === "string" && gesture.handlerName ? gesture.handlerName : typeof gesture.type === "string" ? gesture.type : "";
  const kind = name.replace(/GestureHandler$/, "") || "Gesture";
  const config = gesture.config ?? {};
  const enabled = config.enabled === undefined ? true : typeof config.enabled === "object" ? config.enabled?.value !== false : config.enabled !== false;
  out.push({ kind, enabled, hitSlop: config.hitSlop });
  return out;
}

/** The first host view below a fiber that has a size (a detector's own view can be empty). */
function sizedHost(global: any, fiber: AnyFiber): { host: AnyFiber; frame: Box } | null {
  const first = firstHostFiber(fiber) as AnyFiber | null;
  if (!first) return null;
  const frame = hostBox(global, first);
  if (frame && frame.width > 0 && frame.height > 0) return { host: first, frame };
  for (const child of hostChildren(first)) {
    const f = hostBox(global, child);
    if (f && f.width > 0 && f.height > 0) return { host: child, frame: f };
  }
  return null;
}

function site(fiber: AnyFiber) {
  const s = creationSite(fiber);
  return { stack: s.stack, sourceLocation: s.source };
}

/** The touchable that made a view answer touches (Pressable, TouchableOpacity…), past View and Animated wrappers. */
function touchableKind(host: AnyFiber): string {
  for (let owner = host._debugOwner as AnyFiber | null | undefined, steps = 0; owner && steps < 8; owner = owner._debugOwner as AnyFiber | null, steps++) {
    const name = displayName(owner);
    if (!/^(View|ViewNativeComponent|Animated.*|AnimatedComponent.*|Anonymous|ForwardRef)$/.test(name)) return name;
  }
  return "Touchable";
}

/** What answers touches on the screen shown now: Gesture Handler's gestures and React Native's touchables. */
export function touchAreas(global: any, limit = 400): TouchArea[] {
  const out: TouchArea[] = [];
  const claimed = new Set<AnyFiber>();
  function visit(fiber: AnyFiber | null, selectedTab: string | null) {
    for (let node = fiber; node && out.length < limit; node = node.sibling as AnyFiber | null) {
      if (isInactiveScreen(node, selectedTab) || isDevOverlay(node)) continue;
      const tab = selectedTabOf(node) ?? selectedTab;
      const props = node.memoizedProps ?? {};
      const name = node.tag === HOST_COMPONENT ? "" : displayName(node);
      if (node.tag !== HOST_COMPONENT && (name === "GestureDetector" || HANDLER.test(name))) {
        const found = sizedHost(global, node);
        if (found) {
          const gestures = name === "GestureDetector" ? gestureKinds(props.gesture) : [{ kind: name.replace(/GestureHandler$/, ""), enabled: props.enabled !== false, hitSlop: props.hitSlop }];
          if (gestures.length > 0 && !claimed.has(found.host)) {
            claimed.add(found.host);
            // One area per detector: the hitSlop of its first gesture that has one.
            const hitSlop = gestures.find((g) => g.hitSlop != null)?.hitSlop;
            out.push({
              id: idOf(node as any),
              frame: found.frame,
              hit: grow(found.frame, hitSlop),
              kind: gestures.map((g) => g.kind).join(" + "),
              source: "gesture-handler",
              enabled: gestures.some((g) => g.enabled),
              name,
              ...site(node),
            });
          }
        }
      }
      if (node.tag === HOST_COMPONENT && !claimed.has(node) && (typeof props.onResponderGrant === "function" || typeof props.onClick === "function" && typeof props.onStartShouldSetResponder === "function")) {
        const frame = hostBox(global, node);
        if (frame && frame.width > 0 && frame.height > 0) {
          const disabled = props.accessibilityState?.disabled === true || props["aria-disabled"] === true || props.disabled === true;
          const owned = ownership(node);
          out.push({
            id: idOf(node as any),
            frame,
            hit: grow(frame, props.hitSlop),
            kind: touchableKind(node),
            source: "react-native",
            enabled: !disabled,
            name: owned.owners[0]?.name ?? touchableKind(node),
            stack: owned.site.stack,
            sourceLocation: owned.site.source,
          });
        }
      }
      visit(node.child as AnyFiber | null, tab);
    }
  }
  for (const r of fiberRoots(global)) visit(r.current?.child ?? null, null);
  return out;
}

/* Animation clock ---------------------------------------------------------------------------- */

/**
 * Runs on Reanimated's UI runtime. Frames and animation start times there come from two functions
 * (the frame request and the animation timestamp); both are wrapped to report a virtual time that
 * runs at `speed` and stops while paused, so every worklet animation (withTiming, withSpring,
 * layout animations, keyframes…) slows down or freezes together. A step moves the time one frame on.
 */
export const CLOCK_WORKLET = `(function docksideAnimationClock(speed, paused, stepMs) {
  var g = globalThis;
  var c = g.__docksideClock;
  if (!c) {
    var raf = g.__nativeRequestAnimationFrame;
    var now = g._getAnimationTimestamp;
    if (typeof raf !== 'function' || typeof now !== 'function') return null;
    c = { speed: 1, real: now(), virt: 0, frames: 0, raf: raf, now: now };
    c.virt = c.real;
    c.map = function (t) { return c.virt + (t - c.real) * c.speed; };
    g._getAnimationTimestamp = function () { return c.map(c.now()); };
    g.__nativeRequestAnimationFrame = function (callback) {
      return c.raf(function (t) { c.frames++; callback(c.map(t)); });
    };
    g.__docksideClock = c;
  }
  if (speed !== null && speed !== undefined) {
    var t = c.now();
    c.virt = c.map(t);
    c.real = t;
    c.speed = paused ? 0 : speed;
  }
  if (stepMs) c.virt += stepMs;
  return { speed: c.speed, frames: c.frames, time: c.map(c.now()) };
})`;

/** react-native-worklets (or Reanimated 3's own worklet API) from the bundle. */
export function workletsApi(global: any): any {
  const metro = global.__r;
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  let found: any = null;
  modules?.forEach((m: any, id: number) => {
    if (found || !/node_modules\/(react-native-worklets\/(lib\/module|src)\/index|react-native-reanimated\/(lib\/module|src)\/index)\.(js|ts)$/.test(m?.verboseName ?? "")) return;
    try {
      const exports = m.isInitialized ? m.publicModule?.exports : metro(id);
      if (exports && (typeof exports.runOnUISync === "function" || typeof exports.executeOnUIRuntimeSync === "function" || typeof exports.runOnUI === "function")) found = exports;
    } catch {
      // not loadable
    }
  });
  return found;
}

/** A worklet made from source: what the Worklets Babel plugin produces for a 'worklet' function. */
export function makeWorklet(code: string, hash: number): any {
  const fn: any = function () {
    throw new Error("runs on the UI runtime only");
  };
  fn.__closure = {};
  fn.__workletHash = hash;
  fn.__initData = { code, location: "dockside-runtime", sourceMap: "" };
  return fn;
}

let clockWorklet: any = null;

export interface ClockState {
  speed: number;
  frames: number;
  time: number;
}

/** Sets the speed (1 normal, 0.25 four times slower), pauses, or steps the paused animations. */
export function animationClock(global: any, args: { speed?: number | null; paused?: boolean; stepMs?: number }): ClockState | { error: string } {
  const api = workletsApi(global);
  if (!api) return { error: "This app does not use Reanimated." };
  clockWorklet ??= makeWorklet(CLOCK_WORKLET, 7_391_120_001);
  const params = [args.speed ?? null, !!args.paused, args.stepMs ?? 0];
  try {
    if (typeof api.runOnUISync === "function") return api.runOnUISync(clockWorklet, ...params) ?? { error: "Reanimated's UI runtime has no frame clock to change." };
    if (typeof api.executeOnUIRuntimeSync === "function") return api.executeOnUIRuntimeSync(clockWorklet)(...params) ?? { error: "Reanimated's UI runtime has no frame clock to change." };
    api.runOnUI(clockWorklet)(...params);
    return { speed: args.paused ? 0 : (args.speed ?? 1), frames: -1, time: -1 };
  } catch (e: any) {
    return { error: String(e?.message ?? e) };
  }
}

export function installOverlays(runtime: Runtime, global: any) {
  runtime.register("layoutOverlay", (args: { focus?: number | null }) => layoutOverlay(global, args?.focus ?? null));
  runtime.register("boxModel", (args: { id: number }) => ({ root: rootSize(global), boxes: [], focus: boxModel(global, args.id) }));
  runtime.register("touchAreas", () => ({ root: rootSize(global), areas: touchAreas(global) }));
  runtime.register("animationClock", (args: { speed?: number | null; paused?: boolean; stepMs?: number }) => animationClock(global, args ?? {}));
}
