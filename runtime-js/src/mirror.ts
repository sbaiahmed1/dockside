import type { Runtime } from "./bridge";
import { type Box, creationSite, displayName, type Fiber, fiberRoots, HOST_COMPONENT, HOST_TEXT, hostBox, ownerChain } from "./fiber";
import { measureRoot, rootHostInstance, viewDataAt, viewDataAtNow } from "./inspector";
import { topHostFibers } from "./tree";

/**
 * Device mirroring by meaning rather than by position. Both devices run the same JavaScript, so
 * they have the same React tree: a tap is sent as "this component" and a scroll as "this list,
 * showing this row at the top", and the mirrored app finds the same component on its own screen,
 * whatever its size, platform or scroll speed.
 *
 * An element is named by the components above it, from the root: their names, with React keys
 * where there are some ("FlatList › CellRenderer#16 › ProductCard › Pressable"). Host views are left
 * out, as they differ between iOS and Android. When several elements share a path, the ordinal says
 * which one (in tree order).
 */

type AnyFiber = Fiber & { tag: number; key?: string | null; memoizedProps?: any };

export interface ElementRef {
  path: string[];
  ordinal: number;
  /**
   * The text shown inside, when there is some: what tells apart look-alike elements (five
   * accordions of the same component), whose position among each other can differ by platform.
   */
  text?: string;
  /** Which of the elements with the same path and text this is. */
  textOrdinal?: number;
  /** The testID the developer gave it (or a component just above it), and how many levels up. */
  testID?: string;
  testIDDepth?: number;
  testIDOrdinal?: number;
}

const FUNCTION = 0;
const CLASS = 1;
const FORWARD_REF = 11;
const MEMO = 14;
const SIMPLE_MEMO = 15;

function isComposite(f: AnyFiber): boolean {
  return f.tag === FUNCTION || f.tag === CLASS || f.tag === FORWARD_REF || f.tag === MEMO || f.tag === SIMPLE_MEMO;
}

/** React Navigation keys its screens "name-<random id>": the id differs between devices, the name does not. */
export function stableKey(key: string): string {
  return key.replace(/-[A-Za-z0-9_-]{21}$/, "");
}

function segment(f: AnyFiber): string {
  const name = displayName(f);
  return f.key != null ? `${name}#${stableKey(String(f.key))}` : name;
}

/** The path of the components from the root down to [fiber] (itself included when it is one). */
export function pathOf(fiber: AnyFiber): string[] {
  const path: string[] = [];
  for (let f: AnyFiber | null = fiber; f; f = f.return as AnyFiber | null) if (isComposite(f)) path.push(segment(f));
  return path.reverse();
}

function samePath(a: string[], b: string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = a.length - 1; i >= 0; i--) if (a[i] !== b[i]) return false;
  return true;
}

/** Every composite fiber of the live tree with its path, in tree order. */
function walk(global: any, visit: (fiber: AnyFiber, path: string[]) => boolean | void, limit = 60000) {
  const roots = fiberRoots(global);
  let visited = 0;
  for (let i = roots.length - 1; i >= 0; i--) {
    const top = roots[i].current as AnyFiber | null;
    if (!top?.child) continue;
    // Iterative depth-first walk keeping the current path.
    const path: string[] = [];
    const stack: Array<{ fiber: AnyFiber; depth: number }> = [{ fiber: top, depth: 0 }];
    while (stack.length > 0 && visited++ < limit) {
      const { fiber, depth } = stack.pop()!;
      path.length = depth;
      let childDepth = depth;
      if (isComposite(fiber)) {
        path.push(segment(fiber));
        childDepth = depth + 1;
        if (visit(fiber, path) === true) return;
      }
      // Siblings share the parent's depth; children go one deeper when this is a component.
      if (fiber.sibling) stack.push({ fiber: fiber.sibling as AnyFiber, depth });
      if (fiber.child) stack.push({ fiber: fiber.child as AnyFiber, depth: childDepth });
    }
  }
}

/** The text a component shows (its text views' strings, in order; capped), or "" when none. */
export function textOf(fiber: AnyFiber): string {
  const parts: string[] = [];
  let length = 0;
  const stack: AnyFiber[] = fiber.child ? [fiber.child as AnyFiber] : [];
  while (stack.length > 0 && length < 200) {
    const f = stack.pop()!;
    if (f.tag === HOST_TEXT && (typeof f.memoizedProps === "string" || typeof f.memoizedProps === "number")) {
      const text = String(f.memoizedProps).trim();
      if (text) {
        parts.push(text);
        length += text.length;
      }
    }
    if (f.sibling) stack.push(f.sibling as AnyFiber);
    if (f.child) stack.push(f.child as AnyFiber);
  }
  return parts.join(" ").slice(0, 200);
}

function refOf(global: any, fiber: AnyFiber, withText = true): ElementRef {
  const path = pathOf(fiber);
  const text = withText ? textOf(fiber) : "";
  const tag = withText ? testIdOf(fiber) : null;
  let ordinal = 0;
  let textOrdinal = 0;
  let testIDOrdinal = 0;
  let found = false;
  walk(global, (f, p) => {
    if (f === fiber || f === (fiber as any).alternate) {
      found = true;
      return true;
    }
    if (samePath(p, path)) {
      ordinal++;
      if (text && textOf(f) === text) textOrdinal++;
      if (tag) {
        const other = testIdOf(f);
        if (other && other.id === tag.id && other.depth === tag.depth) testIDOrdinal++;
      }
    }
  });
  if (!found) ordinal = textOrdinal = testIDOrdinal = 0;
  const ref: ElementRef = { path, ordinal };
  if (text) Object.assign(ref, { text, textOrdinal });
  if (tag) Object.assign(ref, { testID: tag.id, testIDDepth: tag.depth, testIDOrdinal });
  return ref;
}

/** Of look-alike candidates (in tree order), the one with the same text as [ref], when there is one. */
function byText(candidates: AnyFiber[], ref: ElementRef): AnyFiber | null {
  if (!ref.text) return null;
  const same = candidates.filter((f) => textOf(f) === ref.text);
  return same.length > 0 ? same[Math.min(ref.textOrdinal ?? 0, same.length - 1)] : null;
}

/** The fiber [ref] names: the same path (at the same ordinal), else the most alike one with the same last component. */
export function resolve(global: any, ref: ElementRef): AnyFiber | null {
  return candidatesFor(global, ref, false).pick;
}

/**
 * The fibers that could be the one [ref] names, most alike first, and the best guess among them
 * from the tree alone (path, test id, text, order). With [all], every look-alike is listed, for the
 * caller to tell them apart by where in the code they were created.
 */
export function candidatesFor(global: any, ref: ElementRef, all: boolean): { list: AnyFiber[]; pick: AnyFiber | null } {
  const last = ref.path[ref.path.length - 1];
  // The exact path first: cheap, and what both devices nearly always share.
  const exact: AnyFiber[] = [];
  const thorough = all || !!ref.text || !!ref.testID;
  walk(global, (f, p) => {
    if (p.length === ref.path.length && p[p.length - 1] === last && samePath(p, ref.path)) {
      exact.push(f);
      if (!thorough && exact.length > ref.ordinal) return true;
    }
  });
  if (exact.length > 0) return choose(exact, ref, exact[Math.min(ref.ordinal, exact.length - 1)]);
  // Else the most alike path (platform-specific wrappers aside). The longest common subsequence is
  // worked out one row per level as the walk goes down: a path shares all but its last component
  // with its parent's, so each fiber costs one row rather than a whole table.
  const target = ref.path;
  const rows: Int32Array[] = [new Int32Array(target.length + 1)];
  let best: AnyFiber[] = [];
  let bestScore = -1;
  const threshold = Math.max(1, Math.floor(ref.path.length * 0.6));
  const close: Array<{ fiber: AnyFiber; score: number }> = [];
  walk(global, (f, p) => {
    const depth = p.length;
    const above = rows[depth - 1];
    const row = (rows[depth] ??= new Int32Array(target.length + 1));
    const name = p[depth - 1];
    for (let j = 1; j <= target.length; j++) {
      row[j] = name === target[j - 1] ? above[j - 1] + 1 : Math.max(above[j], row[j - 1]);
    }
    if (name !== last) return;
    const score = row[target.length];
    if (score >= threshold) close.push({ fiber: f, score });
    if (score > bestScore) {
      bestScore = score;
      best = [f];
    } else if (score === bestScore) best.push(f);
  });
  if (bestScore < threshold) return { list: [], pick: null };
  // Most alike first (stable: tree order among equals).
  const list = close.sort((a, b) => b.score - a.score).map((c) => c.fiber);
  let pick = best[Math.min(ref.ordinal, best.length - 1)];
  // Look-alikes (the same component repeated) tie on path: the text says which one. Among those
  // with the right text, the most alike path.
  if (ref.text) {
    const same = close.filter((c) => textOf(c.fiber) === ref.text);
    if (same.length > 0) {
      const top = same[0].score;
      pick = byText(same.filter((c) => c.score === top).map((c) => c.fiber), ref) ?? pick;
    }
  }
  return choose(list, ref, pick);
}

/** Narrowed to the test id when [ref] has one (and some candidates carry it). */
function choose(list: AnyFiber[], ref: ElementRef, pick: AnyFiber | null) {
  if (ref.testID) {
    const tagged = list.filter((f) => sameTestId(testIdOf(f), ref));
    if (tagged.length > 0) {
      const byOrder = tagged[Math.min(ref.testIDOrdinal ?? 0, tagged.length - 1)];
      return { list: tagged, pick: pick && tagged.includes(pick) ? pick : (byText(tagged, ref) ?? byOrder) };
    }
  }
  if (ref.text && pick && list.length > 1) pick = byText(list, ref) ?? pick;
  return { list, pick };
}

/**
 * The developer's own name for an element: the testID on it or on a component a few levels above
 * (a row with a testID, its button inside), and how many levels up it is.
 */
export function testIdOf(fiber: AnyFiber): { id: string; depth: number } | null {
  let depth = 0;
  for (let f: AnyFiber | null = fiber; f && depth <= 4; f = f.return as AnyFiber | null) {
    const id = f.memoizedProps?.testID ?? f.memoizedProps?.nativeID;
    if (typeof id === "string" && id) return { id, depth };
    if (isComposite(f)) depth++;
  }
  return null;
}

function sameTestId(t: { id: string; depth: number } | null, ref: ElementRef): boolean {
  return !!t && t.id === ref.testID && t.depth === (ref.testIDDepth ?? 0);
}

/**
 * Where in the code an element and the components above it were created (their JSX), closest
 * first: the creation stacks, cut to the frames that matter. The IDE maps them to source lines.
 * Five accordions are all a Pressable from the same line of the accordion component, but each is
 * an accordion from a different line of the screen.
 */
export function sitesOf(fiber: AnyFiber): Array<{ stack?: string; source?: { file: string; line: number; column: number } }> {
  return ownerChain(fiber as any, 4).map((f) => {
    const site = creationSite(f);
    return site.stack ? { ...site, stack: site.stack.split("\n").slice(0, 7).join("\n") } : site;
  });
}

/** The frame covering a component's views. */
function frameOf(global: any, fiber: AnyFiber): Box | null {
  const boxes = topHostFibers(fiber as any)
    .map((h) => hostBox(global, h))
    .filter((b): b is Box => !!b && b.width > 0 && b.height > 0);
  if (boxes.length === 0) return null;
  const left = Math.min(...boxes.map((b) => b.x));
  const top = Math.min(...boxes.map((b) => b.y));
  return { x: left, y: top, width: Math.max(...boxes.map((b) => b.x + b.width)) - left, height: Math.max(...boxes.map((b) => b.y + b.height)) - top };
}

function actionable(f: AnyFiber): boolean {
  const p = f.memoizedProps;
  if (!p || typeof p !== "object") return false;
  return (
    typeof p.onPress === "function" ||
    typeof p.onPressIn === "function" ||
    typeof p.onLongPress === "function" ||
    typeof p.onChangeText === "function" ||
    typeof p.onValueChange === "function" ||
    p.accessible === true
  );
}

/**
 * The app root and its size, right away when the view can say so (new architecture): an answer
 * that waits on a promise only comes back with the app's next native batch, which on an idle app
 * can be hundreds of milliseconds later.
 */
function screenNow(global: any): { root: any; size: { width: number; height: number } } | null | undefined {
  const root = rootHostInstance(global);
  if (!root) return null;
  if (typeof root.getBoundingClientRect !== "function") return undefined;
  try {
    const r = root.getBoundingClientRect();
    return r.width > 0 ? { root, size: { width: r.width, height: r.height } } : null;
  } catch {
    return undefined;
  }
}

async function screen(global: any) {
  const now = screenNow(global);
  if (now !== undefined) return now;
  const root = rootHostInstance(global);
  const size = root ? await measureRoot(root) : null;
  return root && size && size.width > 0 ? { root, size } : null;
}

type Hit = { host: AnyFiber; size: { width: number; height: number } } | null;

/** The host view at a point, right away when possible (undefined when only a promise can tell). */
function hostAtNow(global: any, nx: number, ny: number): Hit | undefined {
  const s = screenNow(global);
  if (s === undefined) return undefined;
  if (!s) return null;
  const data = viewDataAtNow(global, s.root, nx * s.size.width, ny * s.size.height);
  if (data === undefined) return undefined;
  const host = (data?.closestInstance ?? null) as AnyFiber | null;
  return host ? { host, size: s.size } : null;
}

async function hostAt(global: any, nx: number, ny: number): Promise<Hit> {
  const now = hostAtNow(global, nx, ny);
  if (now !== undefined) return now;
  const s = await screen(global);
  if (!s) return null;
  const data = await viewDataAt(global, s.root, nx * s.size.width, ny * s.size.height);
  const host = (data?.closestInstance ?? null) as AnyFiber | null;
  return host ? { host, size: s.size } : null;
}

/** [then] applied to the hit, without a promise when the hit was known at once. */
function withHit<T>(global: any, nx: number, ny: number, then: (hit: Hit) => T): T | Promise<T> {
  const now = hostAtNow(global, nx, ny);
  return now === undefined ? hostAt(global, nx, ny).then(then) : then(now);
}

/**
 * What a touch at a point is on: the closest pressable component (or text field) whose frame holds
 * the point, with where in it the touch is (0–1 across its frame). Null on native views React does
 * not render (a native tab bar, a system alert).
 */
export function elementAt(global: any, nx: number, ny: number) {
  return withHit(global, nx, ny, (hit) => {
    if (!hit) return null;
    return describeAt(global, hit.host, nx * hit.size.width, ny * hit.size.height);
  });
}

/** The closest pressable component above [host] whose frame holds the point (in screen points), described for the other device. */
function describeAt(global: any, host: AnyFiber, x: number, y: number) {
  for (let f: AnyFiber | null = host, steps = 0; f && steps < 60; f = f.return as AnyFiber | null, steps++) {
    if (!isComposite(f) || !actionable(f)) continue;
    let box = frameOf(global, f);
    if (!box || x < box.x || x > box.x + box.width || y < box.y || y > box.y + box.height) continue;
    // An accessible view with no handlers of its own (what Pressable renders) stands for the
    // pressable just above it: that is the element to name.
    if (!hasHandlers(f)) {
      let up = f.return as AnyFiber | null;
      for (let levels = 0; up && levels < 4; up = up.return as AnyFiber | null) {
        if (!isComposite(up)) continue;
        levels++;
        if (hasHandlers(up)) {
          const upBox = frameOf(global, up);
          if (upBox && x >= upBox.x && x <= upBox.x + upBox.width && y >= upBox.y && y <= upBox.y + upBox.height) {
            f = up;
            box = upBox;
          }
          break;
        }
      }
    }
    // The developer's component rather than what it renders on this platform: React Native's
    // Button is a TouchableOpacity on iOS and a TouchableNativeFeedback on Android, both handed
    // the Button's own onPress. Climb while the component above passes down the same handler.
    const own = f;
    for (let up = f.return as AnyFiber | null, levels = 0; up && levels < 4; up = up.return as AnyFiber | null) {
      if (!isComposite(up)) continue;
      levels++;
      if (!sameHandler(up, f)) break;
      f = up;
      levels = 0;
    }
    if (f !== own) box = frameOf(global, f) ?? box;
    return {
      ref: refOf(global, f),
      at: { x: (x - box.x) / box.width, y: (y - box.y) / box.height },
      name: displayName(f),
      sites: sitesOf(f),
      // Presses through Pressability (which puts responder handlers on its view): the app reports those itself.
      pressability: pressesThroughPressability(f),
    };
  }
  return null;
}

/** Whether [up] hands [f] the same press (or change) handler: one element, wrapped. */
function sameHandler(up: AnyFiber, f: AnyFiber): boolean {
  const a = up.memoizedProps;
  const b = f.memoizedProps;
  if (!a || !b) return false;
  for (const key of ["onPress", "onLongPress", "onChangeText", "onValueChange"]) {
    if (typeof b[key] === "function" && a[key] === b[key]) return true;
  }
  return false;
}

function hasHandlers(f: AnyFiber): boolean {
  const p = f.memoizedProps;
  return !!p && (typeof p.onPress === "function" || typeof p.onPressIn === "function" || typeof p.onLongPress === "function" || typeof p.onChangeText === "function" || typeof p.onValueChange === "function");
}

function pressesThroughPressability(f: AnyFiber): boolean {
  const p = f.memoizedProps;
  if (!p || (typeof p.onPress !== "function" && typeof p.onLongPress !== "function")) return false;
  const host = topHostFibers(f as any)[0] as AnyFiber | undefined;
  return typeof host?.memoizedProps?.onResponderRelease === "function";
}

/** Where the element [ref] names is on this screen (fractions of it), at the same spot inside it. */
export function locate(global: any, args: { ref: ElementRef; at?: { x: number; y: number } }) {
  const now = screenNow(global);
  return now === undefined ? screen(global).then((s) => locateOn(global, s, args)) : locateOn(global, now, args);
}

function locateOn(global: any, s: { size: { width: number; height: number } } | null, args: { ref: ElementRef; at?: { x: number; y: number } }, known?: AnyFiber) {
  const fiber = s ? (known ?? resolve(global, args.ref)) : null;
  const box = fiber ? frameOf(global, fiber) : null;
  if (!s || !box) return null;
  const at = args.at ?? { x: 0.5, y: 0.5 };
  const x = box.x + box.width * Math.min(0.95, Math.max(0.05, at.x));
  const y = box.y + box.height * Math.min(0.95, Math.max(0.05, at.y));
  const visible = y >= 0 && y <= s.size.height && x >= 0 && x <= s.size.width;
  return { x: x / s.size.width, y: y / s.size.height, visible };
}

/**
 * Where each look-alike of [ref] is on this screen, with where in the code it was created when
 * there are several (for the IDE to compare with the tapped one's), and which one the tree alone
 * would pick.
 */
export function candidatesAt(global: any, args: { ref: ElementRef; at?: { x: number; y: number } }) {
  const s = screenNow(global);
  const run = (screen: { size: { width: number; height: number } } | null) => {
    if (!screen) return { candidates: [], pick: -1 };
    const { list, pick } = candidatesFor(global, args.ref, true);
    let shown = list.slice(0, 24);
    if (pick && !shown.includes(pick)) shown = [pick, ...shown.slice(0, 23)];
    const several = shown.length > 1;
    const candidates = shown.map((f) => ({ ...(locateOn(global, screen, { ref: args.ref, at: args.at }, f) ?? { x: 0, y: 0, visible: false }), sites: several ? sitesOf(f) : undefined }));
    return { candidates, pick: pick ? shown.indexOf(pick) : -1 };
  };
  return s === undefined ? screen(global).then(run) : run(s);
}

// ---- Scrolling ----

function isScrollView(f: AnyFiber): boolean {
  return f.tag === CLASS && typeof f.stateNode?.scrollTo === "function" && typeof f.stateNode?.getScrollResponder === "function";
}

/** The host fiber behind a native view's public instance (what a ref holds). */
function fiberOfInstance(instance: any): AnyFiber | null {
  return (instance?.__internalInstanceHandle ?? null) as AnyFiber | null;
}

/**
 * The scroll view's own frame and its content's: the content moves up as the view scrolls. The
 * ScrollView says which views those are; guessing from the tree goes wrong with a refresh control,
 * which iOS puts inside the scroll view (before the content) and Android around it.
 */
function scrollFrames(global: any, scroll: AnyFiber) {
  let view: AnyFiber | null = null;
  let content: AnyFiber | null = null;
  try {
    view = fiberOfInstance(scroll.stateNode.getNativeScrollRef?.());
    content = fiberOfInstance(scroll.stateNode.getInnerViewRef?.());
  } catch {
    // older ScrollView
  }
  if (!view || !content) {
    view = topHostFibers(scroll as any)[0] ?? null;
    if (!view) return null;
    // The content is the biggest view inside.
    const inside = topHostFibers({ ...(view as any), tag: -1, child: view.child } as any) as AnyFiber[];
    let best = -1;
    for (const f of inside) {
      const b = hostBox(global, f);
      const size = b ? b.width * b.height : -1;
      if (size > best) {
        best = size;
        content = f;
      }
    }
  }
  const viewBox = hostBox(global, view);
  const contentBox = content ? hostBox(global, content) : null;
  if (!viewBox || !contentBox) return null;
  return { view: viewBox, content: contentBox, contentFiber: content };
}

/** The component of the first row showing at the top of a scroll view, and how far below the top it is. */
function anchorOf(global: any, scroll: AnyFiber, horizontal: boolean) {
  const frames = scrollFrames(global, scroll);
  if (!frames) return null;
  const start = horizontal ? frames.view.x : frames.view.y;
  for (const row of topHostFibers({ ...(frames.contentFiber as any), tag: -1 } as any) as AnyFiber[]) {
    const box = hostBox(global, row);
    if (!box || box.width === 0 || box.height === 0) continue;
    const end = horizontal ? box.x + box.width : box.y + box.height;
    if (end <= start + 1) continue;
    // The row's own component (a list cell keeps the item's key).
    let owner: AnyFiber | null = row.return as AnyFiber | null;
    while (owner && !isComposite(owner)) owner = owner.return as AnyFiber | null;
    if (!owner || owner === scroll) return null;
    let ref = anchorRefs?.get(owner);
    if (!ref) {
      ref = refOf(global, owner);
      anchorRefs?.set(owner, ref);
    }
    return { ref, delta: (horizontal ? box.x : box.y) - start };
  }
  return null;
}

/** The scroll view a point is in, how far it is scrolled and which row is at its top. */
function stateOf(global: any, f: AnyFiber, ref?: ElementRef) {
  const frames = scrollFrames(global, f);
  if (!frames) return null;
  const horizontal = f.memoizedProps?.horizontal === true;
  const offset = horizontal ? frames.view.x - frames.content.x : frames.view.y - frames.content.y;
  return { ref: ref ?? refOf(global, f, false), horizontal, offset, anchor: anchorOf(global, f, horizontal) };
}

/** The scroll view a point is in, how far it is scrolled and which row is at its top. */
export function scrollAt(global: any, nx: number, ny: number) {
  return withHit(global, nx, ny, (hit) => {
    if (!hit) return null;
    for (let f: AnyFiber | null = hit.host; f; f = f.return as AnyFiber | null) {
      if (isScrollView(f)) return stateOf(global, f);
    }
    return null;
  });
}

/** Every scroll view a point is in, innermost first (a carousel inside a list: either may move). */
export function scrollsAt(global: any, nx: number, ny: number) {
  return withHit(global, nx, ny, (hit) => {
    const found: any[] = [];
    for (let f: AnyFiber | null = hit?.host ?? null; f; f = f.return as AnyFiber | null) {
      if (!isScrollView(f)) continue;
      const state = stateOf(global, f);
      if (state) {
        cache.set(JSON.stringify(state.ref), f);
        found.push(state);
      }
    }
    return found;
  });
}

/** Scroll views found by ref, kept while they are on screen: looked up many times a second while following. */
const cache = new Map<string, AnyFiber>();

function scrollByRef(global: any, ref: ElementRef): AnyFiber | null {
  const key = JSON.stringify(ref);
  const known = cache.get(key);
  if (known && scrollFrames(global, known)) return known;
  const found = resolve(global, ref);
  if (!found || !isScrollView(found)) {
    cache.delete(key);
    return null;
  }
  if (cache.size > 50) cache.clear();
  cache.set(key, found);
  return found;
}

/** The current state of the scroll views [refs] names (null for one that is gone). */
export function scrollStates(global: any, refs: ElementRef[]) {
  return refs.map((ref) => {
    const f = scrollByRef(global, ref);
    return f ? stateOf(global, f, ref) : null;
  });
}

/**
 * One step of following a scroll on the other device: the same row at the same place when it is
 * rendered here, else the list moved by as much as the other one moved (it will be next time).
 */
export function scrollFollow(
  global: any,
  args: { ref: ElementRef; horizontal: boolean; offset: number; delta: number; anchor: { ref: ElementRef; delta: number } | null },
) {
  const scroll = scrollByRef(global, args.ref);
  if (!scroll) return false;
  const frames = scrollFrames(global, scroll);
  if (!frames) return false;
  const current = args.horizontal ? frames.view.x - frames.content.x : frames.view.y - frames.content.y;
  const row = args.anchor ? resolve(global, args.anchor.ref) : null;
  const box = row ? frameOf(global, row) : null;
  const wanted = box
    ? (args.horizontal ? box.x - frames.content.x : box.y - frames.content.y) - args.anchor!.delta
    : args.offset <= 0
      ? 0
      : current + args.delta;
  if (Math.abs(wanted - current) >= 0.5) scrollTo(scroll.stateNode, args.horizontal, wanted);
  return true;
}

function scrollTo(instance: any, horizontal: boolean, offset: number) {
  const value = Math.max(0, offset);
  instance.scrollTo(horizontal ? { x: value, y: 0, animated: false } : { x: 0, y: value, animated: false });
}

/**
 * Scrolls the same scroll view to show the same row at the top. A list only renders the rows near
 * what it shows, so when the row is not there yet the offset comes first, then the row is lined up.
 */
export function scrollLike(
  global: any,
  args: { ref: ElementRef; horizontal: boolean; offset: number; anchor: { ref: ElementRef; delta: number } | null },
) {
  const scroll = scrollByRef(global, args.ref);
  if (!scroll) return false;
  const instance = scroll.stateNode;
  const align = () => {
    if (!args.anchor) return false;
    const row = resolve(global, args.anchor.ref);
    const frames = scrollFrames(global, scroll);
    const box = row ? frameOf(global, row) : null;
    if (!frames || !box) return false;
    const inContent = args.horizontal ? box.x - frames.content.x : box.y - frames.content.y;
    scrollTo(instance, args.horizontal, inContent - args.anchor.delta);
    return true;
  };
  if (align()) return true;
  scrollTo(instance, args.horizontal, args.offset);
  return new Promise<boolean>((done) =>
    setTimeout(() => {
      align();
      done(true);
    }, 150),
  );
}

// ---- What the app did: presses reported by the app itself ----

/**
 * Pressable, TouchableOpacity, TextInput and the like all press through React Native's
 * Pressability. Its `_performTransitionSideEffects` is where onPress and onLongPress are called: it
 * is wrapped (on the prototype, so every instance, old or new) to report a press, just before the
 * app's own handler runs and changes the screen. A tap that presses nothing reports nothing; a
 * scroll cancels the press, so it reports nothing either.
 * Found through Metro's module registry (development builds). False when it is not there.
 */
export function hookPresses(global: any, report: (kind: "press" | "longPress", event: any) => void): boolean {
  const pressability =
    findModule(global, (name, exports) => name?.endsWith("Libraries/Pressability/Pressability.js") === true && !!exports) ??
    // Without module names (a custom serializer): the class by its shape.
    findModule(global, (_, exports) => typeof (exports?.default ?? exports)?.prototype?._performTransitionSideEffects === "function");
  const proto = pressability?.prototype;
  if (!proto || typeof proto._performTransitionSideEffects !== "function") return false;
  const state = (proto.__docksideReport ??= { report });
  state.report = report;
  if (proto.__docksideHooked) return true;
  const original = proto._performTransitionSideEffects;
  proto._performTransitionSideEffects = function (this: any, prev: string, next: string, signal: string, event: any) {
    const config = this._config;
    const watching = signal === "RESPONDER_RELEASE" || signal === "LONG_PRESS_DETECTED";
    if (!watching || !config || (typeof config.onPress !== "function" && typeof config.onLongPress !== "function")) {
      return original.call(this, prev, next, signal, event);
    }
    const wrap = (kind: "press" | "longPress", fn: any) =>
      typeof fn === "function"
        ? (e: any) => {
            try {
              state.report(kind, e);
            } catch {
              // never in the app's way
            }
            return fn(e);
          }
        : fn;
    const patched = { ...config, onPress: wrap("press", config.onPress), onLongPress: wrap("longPress", config.onLongPress) };
    this._config = patched;
    try {
      return original.call(this, prev, next, signal, event);
    } finally {
      if (this._config === patched) this._config = config;
    }
  };
  proto.__docksideHooked = true;
  return true;
}

/** Metro's module registry (development builds), or null. */
function metroModules(global: any): any[] | null {
  const metro = global.__r ?? Object.keys(global).filter((k) => k.endsWith("__r")).map((k) => global[k]).find((r) => typeof r?.getModules === "function");
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  if (!modules) return null;
  return typeof modules.values === "function" ? Array.from(modules.values()) : Object.values(modules);
}

/** The exports of the first loaded module [test] accepts (by its path, when Metro kept it, and its exports). */
export function findModule(global: any, test: (name: string | undefined, exports: any) => boolean): any {
  for (const mod of metroModules(global) ?? []) {
    if (!mod?.isInitialized) continue;
    const exports = mod.publicModule?.exports;
    let ok = false;
    try {
      ok = test(typeof mod.verboseName === "string" ? mod.verboseName : undefined, exports);
    } catch {
      // a module whose exports throw when read
    }
    if (ok) return exports?.default ?? exports;
  }
  return null;
}

/** Why presses cannot be hooked (for diagnostics). */
export function pressHookDiagnostics(global: any) {
  const modules = metroModules(global);
  const named = modules?.filter((m) => typeof m?.verboseName === "string" && m.verboseName.includes("Pressability")) ?? [];
  return {
    metro: typeof global.__r,
    getModules: typeof global.__r?.getModules,
    modules: modules?.length ?? -1,
    pressability: named.map((m) => ({ name: m.verboseName, initialized: !!m.isInitialized, exports: Object.keys(m.publicModule?.exports ?? {}) })),
  };
}

/** The pressed element, described for the other device: the press event's view, up to its pressable component. */
export function pressOf(global: any, event: any) {
  const target = event?.currentTarget ?? event?.target;
  const host = fiberOfInstance(target) ?? (target && typeof target === "object" && "return" in target ? (target as AnyFiber) : null);
  if (!host) return null;
  const native = event?.nativeEvent ?? {};
  let x = typeof native.pageX === "number" ? native.pageX : NaN;
  let y = typeof native.pageY === "number" ? native.pageY : NaN;
  if (Number.isNaN(x) || Number.isNaN(y)) {
    const box = hostBox(global, host);
    if (!box) return null;
    x = box.x + box.width / 2;
    y = box.y + box.height / 2;
  }
  return describeAt(global, host, x, y);
}

// ---- Scrolls, streamed by the app while they move ----

/** Rows found at the top of a scroll view during a watch, by fiber: named once, not every frame. */
let anchorRefs: Map<AnyFiber, ElementRef> | null = null;

let watch: { id: number; refs: ElementRef[]; last: number[]; released: boolean; stillSince: number; still: number; moved: boolean; startedAt: number } | null = null;

const nextFrame = (global: any, f: () => void) =>
  typeof global.requestAnimationFrame === "function" ? global.requestAnimationFrame(f) : setTimeout(f, 16);

/**
 * Watches the scroll views under a point from now on, sending their state each frame they move
 * (`mirrorScroll`), and once they are at rest after the finger lifted (`mirrorScrollEnd`).
 * Returns their state now.
 */
export function watchScrolls(runtime: Runtime, global: any, args: { x: number; y: number; id: number }) {
  const start = (states: any[]) => {
    // A new touch while the last scroll still coasts: that one is over for the IDE (it is waiting on it).
    const previous = watch;
    if (previous) runtime.send("mirrorScrollEnd", { id: previous.id, moved: previous.moved, states: scrollStates(global, previous.refs).filter(Boolean) });
    anchorRefs = new Map();
    if (states.length === 0) {
      watch = null;
      return states;
    }
    const now = Date.now();
    watch = { id: args.id, refs: states.map((s) => s.ref), last: states.map((s) => s.offset), released: false, stillSince: now, still: 0, moved: false, startedAt: now };
    const current = watch;
    const tick = () => {
      if (watch !== current) return;
      const states = scrollStates(global, current.refs);
      const changed: any[] = [];
      states.forEach((state, i) => {
        if (!state) return;
        const delta = state.offset - current.last[i];
        if (Math.abs(delta) < 0.5) return;
        current.last[i] = state.offset;
        changed.push({ ...state, delta });
      });
      const t = Date.now();
      if (changed.length > 0) {
        current.moved = true;
        current.still = 0;
        current.stillSince = t;
        runtime.send("mirrorScroll", { id: current.id, states: changed });
      } else if (current.released && ++current.still >= 4 && t - current.stillSince > 150) {
        watch = null;
        anchorRefs = null;
        runtime.send("mirrorScrollEnd", { id: current.id, moved: current.moved, states: states.filter(Boolean) });
        return;
      } else if (t - current.stillSince > 30000) {
        watch = null;
        anchorRefs = null;
        runtime.send("mirrorScrollEnd", { id: current.id, moved: current.moved, states: states.filter(Boolean) });
        return;
      }
      nextFrame(global, tick);
    };
    nextFrame(global, tick);
    return states;
  };
  const found = scrollsAt(global, args.x, args.y);
  return found && typeof (found as any).then === "function" ? (found as Promise<any[]>).then(start) : start(found as any[]);
}

/** The finger lifted: the watch ends once the scroll views are at rest. */
export function releaseScrolls(id: number) {
  if (watch && watch.id === id) {
    watch.released = true;
    watch.stillSince = Math.max(watch.stillSince, Date.now() - 1);
  }
  return !!watch;
}

/** The state of every scroll view on screen (for bringing the other device back in line). */
export function scrollsOnScreen(global: any) {
  const s = screenNow(global);
  const run = (screen: { size: { width: number; height: number } } | null) => {
    if (!screen) return [];
    const found: any[] = [];
    walk(global, (f) => {
      if (!isScrollView(f) || found.length >= 12) return;
      const frames = scrollFrames(global, f);
      if (!frames) return;
      const v = frames.view;
      if (v.width <= 0 || v.height <= 0 || v.x >= screen.size.width || v.y >= screen.size.height || v.x + v.width <= 0 || v.y + v.height <= 0) return;
      const state = stateOf(global, f);
      if (state) found.push(state);
    });
    return found;
  };
  return s === undefined ? screen(global).then(run) : run(s);
}

/** Where the pressable elements on screen were created, for the IDE to look the lines up ahead of a tap. */
export function sitesOnScreen(global: any) {
  const s = screenNow(global);
  const run = (screen: { size: { width: number; height: number } } | null) => {
    if (!screen) return [];
    const sites: any[] = [];
    walk(global, (f) => {
      if (sites.length >= 60 || !actionable(f)) return;
      const box = frameOf(global, f);
      if (!box || box.y > screen.size.height || box.y + box.height < 0) return;
      sites.push(sitesOf(f));
    });
    return sites;
  };
  return s === undefined ? screen(global).then(run) : run(s);
}

export function installMirror(runtime: Runtime, global: any) {
  // Presses are reported only while mirroring: no cost otherwise.
  let observing = false;
  const report = (kind: "press" | "longPress", event: any) => {
    if (!observing) return;
    const element = pressOf(global, event);
    if (!element) return;
    let route: unknown = null;
    try {
      route = (runtime.call("routerState") as any)?.current ?? null;
    } catch {
      // no router
    }
    runtime.send("mirrorPress", { kind, ...element, route, at: element.at, time: Date.now() });
  };
  runtime.register("mirrorObserve", (args: { on: boolean }) => {
    observing = !!args?.on;
    return observing ? hookPresses(global, report) : false;
  });
  runtime.register("mirrorPressHookDiagnostics", () => pressHookDiagnostics(global));
  runtime.register("mirrorWatchScrolls", (args: { x: number; y: number; id: number }) => watchScrolls(runtime, global, args));
  runtime.register("mirrorReleaseScrolls", (args: { id: number }) => releaseScrolls(args.id));
  runtime.register("mirrorScrollsOnScreen", () => scrollsOnScreen(global));
  runtime.register("mirrorSitesOnScreen", () => sitesOnScreen(global));
  runtime.register("mirrorElementAt", (args: { x: number; y: number }) => elementAt(global, args.x, args.y));
  runtime.register("mirrorCandidates", (args: { ref: ElementRef; at?: { x: number; y: number } }) => candidatesAt(global, args));
  runtime.register("mirrorLocate", (args: { ref: ElementRef; at?: { x: number; y: number } }) => locate(global, args));
  runtime.register("mirrorScrollAt", (args: { x: number; y: number }) => scrollAt(global, args.x, args.y));
  runtime.register("mirrorScrollLike", (args: any) => scrollLike(global, args));
  runtime.register("mirrorScrollsAt", (args: { x: number; y: number }) => scrollsAt(global, args.x, args.y));
  runtime.register("mirrorScrollStates", (args: { refs: ElementRef[] }) => scrollStates(global, args.refs));
  runtime.register("mirrorScrollFollow", (args: any) => scrollFollow(global, args));
}
