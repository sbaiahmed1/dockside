import type { Runtime } from "./bridge";
import { idOf } from "./tree";
import {
  creationSite,
  devtoolsHook,
  displayName,
  type Fiber,
  fiberRoots,
  firstHostFiber,
  ownerChain,
  publicInstance,
  renderers,
  hostBox,
  type CreationSite,
} from "./fiber";
import { isDevOverlay, isInactiveScreen, selectedTabOf } from "./a11y";

export interface Rect {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface InspectedItem extends CreationSite {
  name: string;
  /** The component's id in the component tree. */
  id?: number;
  /** Host (native) components are leaves like View/Text; the IDE prefers user components. */
  host: boolean;
}

export interface InspectResult {
  /** The inspected element's frame and the root's size, in density-independent pixels. */
  frame: Rect | null;
  root: { width: number; height: number };
  items: InspectedItem[];
}

export function measureRoot(instance: any): Promise<{ width: number; height: number } | null> {
  return new Promise((resolve) => {
    if (!instance) return resolve(null);
    try {
      if (typeof instance.getBoundingClientRect === "function") {
        const r = instance.getBoundingClientRect();
        return resolve({ width: r.width, height: r.height });
      }
      if (typeof instance.measureInWindow === "function") {
        instance.measureInWindow((_x: number, _y: number, width: number, height: number) => resolve({ width, height }));
        return;
      }
    } catch {
      // fall through
    }
    resolve(null);
  });
}

/**
 * Whether a host view is still on screen. A root can outlive its surface (LogBox's on Android, a
 * closed window): its views keep a public instance whose native node is gone, which the renderer
 * rejects ("getInspectorDataForViewAtPoint expects to receive a host component") without answering.
 */
export function isLiveHost(fiber: Fiber, instance: any): boolean {
  if (!instance) return false;
  const state: any = fiber.stateNode;
  // New architecture: { node, canonical }.
  if (state && typeof state === "object" && "canonical" in state) {
    if (state.node == null) return false;
    const handle = instance.__internalInstanceHandle ?? instance._internalInstanceHandle;
    if (handle == null) return false;
    if (handle.stateNode != null && handle.stateNode.node == null) return false;
  }
  return true;
}

function area(instance: any): number {
  try {
    if (typeof instance.getBoundingClientRect === "function") {
      const r = instance.getBoundingClientRect();
      return Math.max(0, r.width) * Math.max(0, r.height);
    }
  } catch {
    // measured later
  }
  return -1;
}

/**
 * The first host view of every app root that is still on screen, best first: the largest (the app,
 * not a small overlay root), the most recently mounted among equals.
 */
export function rootHostInstances(global: any): any[] {
  const roots = fiberRoots(global);
  const found: { instance: any; area: number }[] = [];
  for (let i = roots.length - 1; i >= 0; i--) {
    const host = firstHostFiber(roots[i].current);
    if (!host) continue;
    const instance = publicInstance(host);
    if (!isLiveHost(host, instance)) continue;
    if (found.some((f) => f.instance === instance)) continue;
    found.push({ instance, area: area(instance) });
  }
  // Stable: equal areas keep the most recent first.
  return found.sort((a, b) => b.area - a.area).map((f) => f.instance);
}

/** The app's root view: the first host view of the main root still on screen. */
export function rootHostInstance(global: any): any {
  return rootHostInstances(global)[0] ?? null;
}

/**
 * The renderers that can inspect [root]: the one whose fiber roots hold it. Another renderer (the
 * legacy one next to Fabric) rejects the view, logging "expects to receive a host component", and
 * never calls back. All renderers when none matches.
 */
export function renderersFor(global: any, root: any): any[] {
  const hook = devtoolsHook(global);
  if (hook?.renderers && typeof hook.getFiberRoots === "function") {
    for (const [id, renderer] of hook.renderers.entries()) {
      const set = hook.getFiberRoots(id);
      let owns = false;
      set?.forEach((r: any) => {
        const host = firstHostFiber(r.current);
        if (host && publicInstance(host) === root) owns = true;
      });
      if (owns) return [renderer];
    }
  }
  return renderers(global);
}

/**
 * The renderer's data for the view at a point when it answers at once (Fabric does), undefined when
 * it would answer later: a caller in a hurry then avoids waiting for a promise.
 */
export function viewDataAtNow(global: any, root: any, x: number, y: number): any | null | undefined {
  let answer: any = undefined;
  let asked = 0;
  for (const renderer of renderersFor(global, root)) {
    const fn = renderer?.rendererConfig?.getInspectorDataForViewAtPoint;
    if (typeof fn !== "function") continue;
    asked++;
    let replied = false;
    try {
      fn(root, x, y, (data: any) => {
        replied = true;
        if (answer === undefined || answer === null) answer = data && data.hierarchy && data.hierarchy.length > 0 ? data : null;
      });
    } catch {
      replied = true;
      if (answer === undefined) answer = null;
    }
    if (!replied) return undefined;
    if (answer) return answer;
  }
  return asked === 0 ? null : (answer ?? null);
}

export function viewDataAt(global: any, root: any, x: number, y: number): Promise<any | null> {
  return new Promise((resolve) => {
    let pending = 0;
    let done = false;
    const finish = (data: any) => {
      if (done) return;
      if (data && data.hierarchy && data.hierarchy.length > 0) {
        done = true;
        resolve(data);
      } else if (--pending <= 0) {
        done = true;
        resolve(null);
      }
    };
    for (const renderer of renderersFor(global, root)) {
      const fn = renderer?.rendererConfig?.getInspectorDataForViewAtPoint;
      if (typeof fn !== "function") continue;
      pending++;
      try {
        fn(root, x, y, finish);
      } catch {
        finish(null);
      }
    }
    if (pending === 0) resolve(null);
    setTimeout(() => {
      if (!done) {
        done = true;
        resolve(null);
      }
    }, 1500);
  });
}

/** Builds the owner chain of the element at a point, closest first. */
export function describeChain(closest: Fiber): InspectedItem[] {
  return ownerChain(closest).map((fiber) => ({
    name: displayName(fiber),
    id: idOf(fiber as any),
    host: typeof (fiber.elementType ?? fiber.type) === "string",
    ...creationSite(fiber),
  }));
}

/**
 * Whether [fiber] is inside a screen that stays mounted but is not shown: an inactive tab or a stack
 * screen below the current one. Fabric's hit test still finds their views, which keep their frames.
 */
export function inHiddenScreen(fiber: Fiber): boolean {
  const path: Fiber[] = [];
  for (let f: Fiber | null = fiber; f; f = f.return) path.unshift(f);
  let tab: string | null = null;
  for (const f of path) {
    tab = selectedTabOf(f as any) ?? tab;
    if (isInactiveScreen(f as any, tab)) return true;
  }
  return false;
}

/** The committed fiber of the root whose first host view is [root]. */
export function rootFiberOf(global: any, root: any): Fiber | null {
  for (const r of fiberRoots(global)) {
    const host = firstHostFiber(r.current);
    if (host && publicInstance(host) === root) return r.current;
  }
  return null;
}

/**
 * The topmost host view of the screen shown now under ([x], [y]) (in [root]'s coordinates), and its
 * frame there: a hit test in JavaScript that skips hidden screens and LogBox, for when the renderer's
 * finds a view of one. Later siblings and children are drawn over earlier ones; a view is entered only
 * when the point is in it.
 */
export function shownHostAt(global: any, root: any, x: number, y: number): { fiber: Fiber; frame: Rect } | null {
  const rootFiber = rootFiberOf(global, root);
  const rootHost = rootFiber && firstHostFiber(rootFiber);
  if (!rootFiber || !rootHost) return null;
  const origin = hostBox(global, rootHost) ?? { x: 0, y: 0, width: 0, height: 0 };
  const px = origin.x + x;
  const py = origin.y + y;
  let best: { fiber: Fiber; frame: Rect } | null = null;
  const visit = (first: Fiber | null, tab: string | null) => {
    for (let node = first; node; node = node.sibling) {
      if (isInactiveScreen(node as any, tab) || isDevOverlay(node as any)) continue;
      const selected = selectedTabOf(node as any) ?? tab;
      if (node.tag === 5) {
        // As the native hit test: views that take no touches (React Native's DebuggingOverlay over the
        // whole app) are not found, nor what is in them for "none".
        const events = pointerEventsOf(node);
        if (events === "none") continue;
        const box = hostBox(global, node);
        if (!box || px < box.x || py < box.y || px > box.x + box.width || py > box.y + box.height) continue;
        if (events !== "box-none") best = { fiber: node, frame: { x: box.x - origin.x, y: box.y - origin.y, width: box.width, height: box.height } };
        if (events === "box-only") continue;
      }
      visit(node.child, selected);
    }
  };
  visit(rootFiber.child, null);
  return best;
}

/** A host view's pointerEvents, from its prop or its style (the style wins, as in React Native). */
export function pointerEventsOf(fiber: Fiber): string | undefined {
  const props: any = (fiber as any).memoizedProps ?? {};
  let fromStyle: string | undefined;
  const read = (style: any) => {
    if (Array.isArray(style)) style.forEach(read);
    else if (style && typeof style === "object" && typeof style.pointerEvents === "string") fromStyle = style.pointerEvents;
  };
  read(props.style);
  return fromStyle ?? (typeof props.pointerEvents === "string" ? props.pointerEvents : undefined);
}

/** Host views of containers iOS presents natively (a sheet or a modal): their content is laid out from their own origin. */
const PRESENTED = /^(RNSModalScreen|RCTModalHostView|ModalHostView)$/;

export interface Point {
  x: number;
  y: number;
}

/**
 * Where a natively presented container sits on the screen. Fabric lays a sheet's content out from
 * (0, 0), as if it filled the screen; iOS shows it lower (a page sheet, a form sheet with detents,
 * anchored at the bottom on a phone) or centered (a form sheet on an iPad).
 */
export function presentedOffset(box: Rect, root: { width: number; height: number }): Point {
  const narrower = box.width < root.width - 1;
  const shorter = box.height < root.height - 1;
  if (narrower) return { x: (root.width - box.width) / 2, y: (root.height - box.height) / 2 };
  if (shorter) return { x: 0, y: root.height - box.height };
  return { x: 0, y: 0 };
}

/** The presented containers on screen in [root]'s tree, in drawing order (the topmost last). */
export function presentedContainers(global: any, root: any): Fiber[] {
  const rootFiber = rootFiberOf(global, root);
  if (!rootFiber) return [];
  const found: Fiber[] = [];
  const visit = (first: Fiber | null, tab: string | null) => {
    for (let node = first; node; node = node.sibling) {
      if (isInactiveScreen(node as any, tab) || isDevOverlay(node as any)) continue;
      if (node.tag === 5 && PRESENTED.test(String(node.type ?? ""))) found.push(node);
      visit(node.child, selectedTabOf(node as any) ?? tab);
    }
  };
  visit(rootFiber.child, null);
  return found;
}

/** The screen offset of the presented container [fiber] is in (0, 0 outside any). */
export function offsetOf(global: any, fiber: Fiber, root: { width: number; height: number }): Point {
  for (let f: Fiber | null = fiber; f; f = f.return) {
    if (f.tag === 5 && PRESENTED.test(String(f.type ?? ""))) {
      const box = hostBox(global, f);
      return box ? presentedOffset(box, root) : { x: 0, y: 0 };
    }
  }
  return { x: 0, y: 0 };
}

export async function inspectAt(global: any, nx: number, ny: number): Promise<InspectResult> {
  let empty: InspectResult | null = null;
  // The best root first; another one (a second surface) when nothing is found there.
  for (const root of rootHostInstances(global)) {
    const size = await measureRoot(root);
    if (!size || size.width === 0) continue;
    if (!empty) empty = { frame: null, root: size, items: [] };
    // Over a sheet, the point is moved into the sheet's own coordinates, and the frame found back.
    const top = presentedContainers(global, root).pop();
    const box = top ? hostBox(global, top) : null;
    const offset = box ? presentedOffset(box, size) : { x: 0, y: 0 };
    const x = nx * size.width - offset.x;
    const y = ny * size.height - offset.y;
    const shift = (frame: Rect | null) => frame && { ...frame, x: frame.x + offset.x, y: frame.y + offset.y };
    // Outside the sheet (the dimmed screen above a page sheet) nothing can be picked.
    if (box && (x < 0 || y < 0 || x > box.width || y > box.height)) continue;
    const data = await viewDataAt(global, root, x, y);
    if (data) {
      // Fabric found a view of a tab or screen that is mounted but not shown: look again, without them.
      if (data.closestInstance && inHiddenScreen(data.closestInstance)) {
        const shown = shownHostAt(global, root, x, y);
        if (shown) return { frame: shift(shown.frame), root: size, items: describeChain(shown.fiber) };
      }
      const result = resultOf(data, size);
      return { ...result, frame: shift(result.frame) };
    }
  }
  return empty ?? { frame: null, root: { width: 0, height: 0 }, items: [] };
}

function resultOf(data: any, size: { width: number; height: number }): InspectResult {
  const frame = data.frame ? { x: data.frame.left, y: data.frame.top, width: data.frame.width, height: data.frame.height } : null;
  const closest: Fiber | null = data.closestInstance ?? null;
  const items = closest ? describeChain(closest) : (data.hierarchy ?? []).slice().reverse().map((h: any) => ({ name: h.name, host: false }));
  return { frame, root: size, items };
}

export function installInspector(runtime: Runtime, global: any) {
  runtime.register("inspectAt", (args: { x: number; y: number }) => inspectAt(global, args.x, args.y));
}
