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

/** The first host view of the most recently mounted app root. */
export function rootHostInstance(global: any): any {
  const roots = fiberRoots(global);
  for (let i = roots.length - 1; i >= 0; i--) {
    const host = firstHostFiber(roots[i].current);
    if (host) return publicInstance(host);
  }
  return null;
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
  const root = rootHostInstance(global);
  const size = (await measureRoot(root)) ?? { width: 0, height: 0 };
  const empty: InspectResult = { frame: null, root: size, items: [] };
  if (!root || size.width === 0) return empty;
  const data = await viewDataAt(global, root, nx * size.width, ny * size.height);
  if (!data) return empty;
  const frame = data.frame ? { x: data.frame.left, y: data.frame.top, width: data.frame.width, height: data.frame.height } : null;
  const closest: Fiber | null = data.closestInstance ?? null;
  const items = closest ? describeChain(closest) : (data.hierarchy ?? []).slice().reverse().map((h: any) => ({ name: h.name, host: false }));
  return { frame, root: size, items };
}

export function installInspector(runtime: Runtime, global: any) {
  runtime.register("inspectAt", (args: { x: number; y: number }) => inspectAt(global, args.x, args.y));
}
