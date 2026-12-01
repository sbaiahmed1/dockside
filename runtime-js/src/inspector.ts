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
  type CreationSite,
} from "./fiber";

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

export async function inspectAt(global: any, nx: number, ny: number): Promise<InspectResult> {
  let empty: InspectResult | null = null;
  // The best root first; another one (a second surface) when nothing is found there.
  for (const root of rootHostInstances(global)) {
    const size = await measureRoot(root);
    if (!size || size.width === 0) continue;
    if (!empty) empty = { frame: null, root: size, items: [] };
    const data = await viewDataAt(global, root, nx * size.width, ny * size.height);
    if (data) return resultOf(data, size);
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
