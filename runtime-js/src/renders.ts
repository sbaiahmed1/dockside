import type { Runtime } from "./bridge";
import { devtoolsHook, displayName, type Fiber, firstHostFiber, hostBox } from "./fiber";
import { rootHostInstance } from "./inspector";

/**
 * Re-render outlines: watches React commits through the DevTools hook, finds components that
 * rendered, measures their first host view and reports batches of rectangles to the IDE, which
 * draws them over the device image.
 */

const COMPOSITE_TAGS = new Set([0, 1, 11, 14, 15]); // function, class, forwardRef, memo, simple memo
const FLUSH_MS = 120;
const MAX_ITEMS = 200;

export function didRender(fiber: Fiber & { alternate?: Fiber | null; memoizedState?: unknown }): boolean {
  const previous = fiber.alternate as (Fiber & { memoizedState?: unknown }) | null | undefined;
  if (!previous) return true; // mounted in this commit
  return previous.memoizedProps !== fiber.memoizedProps || previous.memoizedState !== fiber.memoizedState;
}

/** Composite fibers that rendered in the committed tree. */
export function renderedComponents(root: Fiber, limit = MAX_ITEMS): Fiber[] {
  const result: Fiber[] = [];
  const stack: Fiber[] = root ? [root] : [];
  while (stack.length > 0 && result.length < limit) {
    const fiber = stack.pop()!;
    if (COMPOSITE_TAGS.has(fiber.tag) && didRender(fiber as any)) result.push(fiber);
    if (fiber.sibling) stack.push(fiber.sibling);
    if (fiber.child) stack.push(fiber.child);
  }
  return result;
}

interface Box {
  x: number;
  y: number;
  width: number;
  height: number;
}

function measure(instance: any): Box | null {
  try {
    if (instance && typeof instance.getBoundingClientRect === "function") {
      const r = instance.getBoundingClientRect();
      return { x: r.x ?? r.left, y: r.y ?? r.top, width: r.width, height: r.height };
    }
  } catch {
    // unmounted
  }
  return null;
}

export function installRenders(runtime: Runtime, global: any) {
  let enabled = false;
  const pending = new Map<string, { box: Box; name: string; count: number }>();
  // Per component instance: a fiber and its alternate are the same instance. Weak, so unmounted
  // components are let go.
  let counts = new WeakMap<object, number>();
  let timer: unknown = null;

  function flush() {
    timer = null;
    if (!enabled || pending.size === 0) return;
    const root = measure(rootHostInstance(global));
    const items = Array.from(pending.values()).slice(0, MAX_ITEMS);
    pending.clear();
    runtime.send("renders", { root: root ? { width: root.width, height: root.height } : null, items });
  }

  /** How many times this instance rendered since the outlines were turned on (ten rows rendering once each are each ×1). */
  function renderCount(fiber: any): number {
    const count = (counts.get(fiber) ?? (fiber.alternate ? counts.get(fiber.alternate) : undefined) ?? 0) + 1;
    counts.set(fiber, count);
    if (fiber.alternate) counts.set(fiber.alternate, count);
    return count;
  }

  function onCommit(fiberRoot: any) {
    if (!enabled) return;
    const current = fiberRoot?.current;
    if (!current) return;
    for (const fiber of renderedComponents(current)) {
      const host = firstHostFiber(fiber);
      if (!host) continue;
      const box = hostBox(global, host);
      if (!box || box.width <= 0 || box.height <= 0) continue;
      const name = displayName(fiber);
      const count = renderCount(fiber);
      const key = `${Math.round(box.x)}:${Math.round(box.y)}:${Math.round(box.width)}:${Math.round(box.height)}`;
      pending.set(key, { box, name, count });
    }
    if (pending.size > 0 && timer === null) timer = setTimeout(flush, FLUSH_MS);
  }

  // The hook is patched once per JS context and forwards to the current runtime's handler, so a
  // newer runtime injected later takes over without patching twice.
  global.__DOCKSIDE_RENDER_SINK__ = onCommit;

  function patchHook(): boolean {
    const hook = devtoolsHook(global);
    if (!hook) return false;
    if (hook.__docksideRenders) return true;
    const original = hook.onCommitFiberRoot;
    hook.onCommitFiberRoot = function (this: unknown, rendererId: unknown, root: unknown, ...rest: unknown[]) {
      try {
        global.__DOCKSIDE_RENDER_SINK__?.(root);
      } catch {
        // never interfere with React
      }
      return typeof original === "function" ? original.call(this, rendererId, root, ...rest) : undefined;
    };
    hook.__docksideRenders = true;
    return true;
  }

  runtime.register("setRenderOutlines", (on: boolean) => {
    enabled = !!on;
    counts = new WeakMap();
    pending.clear();
    return enabled && patchHook();
  });
}
