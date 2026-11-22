/** Helpers over React internals reached through the DevTools global hook (development builds only). */

export interface Fiber {
  tag: number;
  type: any;
  elementType?: any;
  stateNode: any;
  return: Fiber | null;
  child: Fiber | null;
  sibling: Fiber | null;
  memoizedProps?: any;
  _debugOwner?: Fiber | null;
  _debugStack?: { stack?: string } | null;
  _debugSource?: { fileName: string; lineNumber: number; columnNumber?: number } | null;
}

export const HOST_COMPONENT = 5;
export const HOST_TEXT = 6;

export function devtoolsHook(global: any): any | undefined {
  return global.__REACT_DEVTOOLS_GLOBAL_HOOK__;
}

/** Every renderer registered with the hook (React Native has one per architecture in use). */
export function renderers(global: any): any[] {
  const hook = devtoolsHook(global);
  if (!hook || !hook.renderers) return [];
  return Array.from(hook.renderers.values());
}

/** Current fiber roots across renderers. */
export function fiberRoots(global: any): any[] {
  const hook = devtoolsHook(global);
  if (!hook || !hook.renderers || typeof hook.getFiberRoots !== "function") return [];
  const roots: any[] = [];
  for (const id of hook.renderers.keys()) {
    const set = hook.getFiberRoots(id);
    if (set) set.forEach((root: any) => roots.push(root));
  }
  return roots;
}

/** The first host component below a fiber, depth-first. */
export function firstHostFiber(fiber: Fiber | null): Fiber | null {
  let node = fiber;
  while (node) {
    if (node.tag === HOST_COMPONENT) return node;
    if (node.child) {
      node = node.child;
      continue;
    }
    while (node && !node.sibling) {
      if (node === fiber) return null;
      node = node.return;
    }
    node = node ? node.sibling : null;
  }
  return null;
}

/** The public instance (what refs receive) of a host fiber, for both architectures. */
export function publicInstance(fiber: Fiber): any {
  const node = fiber.stateNode;
  if (!node) return null;
  // New architecture: { node, canonical: { publicInstance } }, the instance possibly not created yet.
  if (node.canonical) return node.canonical.publicInstance ?? null;
  return node;
}

export interface Box {
  x: number;
  y: number;
  width: number;
  height: number;
}

/**
 * The frame of a host view in density-independent pixels. On the new architecture a view's public
 * instance is only created when something asks for it (a ref), so views without one are measured
 * through Fabric's UI manager instead.
 */
export function hostBox(global: any, fiber: Fiber): Box | null {
  try {
    const instance = publicInstance(fiber);
    if (instance && typeof instance.getBoundingClientRect === "function") {
      const r = instance.getBoundingClientRect();
      return { x: r.x ?? r.left, y: r.y ?? r.top, width: r.width, height: r.height };
    }
    const node = fiber.stateNode?.node;
    const ui = global.nativeFabricUIManager;
    if (node && ui && typeof ui.getBoundingClientRect === "function") {
      // includeTransform: also applies scroll offsets and content insets (as the public
      // instance's getBoundingClientRect does); without it, content inside a scrolled view is
      // measured where it would be unscrolled.
      const r = ui.getBoundingClientRect(node, true);
      if (Array.isArray(r) && r.length >= 4) return { x: r[0], y: r[1], width: r[2], height: r[3] };
    }
  } catch {
    // unmounted
  }
  return null;
}

export function displayName(fiber: Fiber): string {
  const type = fiber.elementType ?? fiber.type;
  if (typeof type === "string") return type;
  if (!type) return "Anonymous";
  if (type.displayName) return type.displayName;
  if (type.name) return type.name;
  // forwardRef / memo
  if (type.render) return type.render.displayName || type.render.name || "ForwardRef";
  if (type.type) return type.type.displayName || type.type.name || "Memo";
  return "Anonymous";
}

/** Where an element was created: React 19 keeps the creation stack, React 18 a JSX source location. */
export interface CreationSite {
  stack?: string;
  source?: { file: string; line: number; column: number };
}

export function creationSite(fiber: Fiber): CreationSite {
  const site: CreationSite = {};
  const stack = fiber._debugStack?.stack;
  if (typeof stack === "string") site.stack = stack;
  const source = fiber._debugSource;
  if (source && source.fileName) {
    site.source = { file: source.fileName, line: source.lineNumber, column: source.columnNumber ?? 0 };
  }
  return site;
}

/** The chain of owners (components that rendered this one), closest first. */
export function ownerChain(fiber: Fiber, limit = 30): Fiber[] {
  const chain: Fiber[] = [];
  let node: Fiber | null | undefined = fiber;
  const seen = new Set<Fiber>();
  while (node && chain.length < limit && !seen.has(node)) {
    seen.add(node);
    chain.push(node);
    node = node._debugOwner ?? null;
  }
  return chain;
}
