import { accessibleContent, flattenStyle, textContent } from "./a11y";
import type { Runtime } from "./bridge";
import { metroModules } from "./conditions";
import { type Box, type Fiber, fiberRoots, HOST_COMPONENT, hostBox } from "./fiber";
import { measureRoot, rootHostInstance, viewDataAt } from "./inspector";

type AnyFiber = Fiber & { tag: number; memoizedProps?: any };

/**
 * For recorded tests (Maestro flows): what is under a point (to name a tap by its text or test id)
 * and where an element with a text or test id is (to replay it).
 */

/** What a tap at a point is on: the closest test id, accessible label or text, going up from the view hit. */
export async function describeAt(global: any, nx: number, ny: number) {
  const root = rootHostInstance(global);
  const size = root ? await measureRoot(root) : null;
  if (!root || !size) return null;
  const data = await viewDataAt(global, root, nx * size.width, ny * size.height);
  let fiber: AnyFiber | null = data?.closestInstance ?? null;
  let text: string | null = null;
  for (let f = fiber, steps = 0; f && steps < 40; f = f.return as AnyFiber | null, steps++) {
    // Components carry the test id and label too (a TextInput's native view may not).
    const p = f.memoizedProps ?? {};
    if (typeof p === "object" && typeof p.testID === "string" && p.testID) return { id: p.testID, text: null, label: null };
    const label = typeof p === "object" && typeof p.accessibilityLabel === "string" ? p.accessibilityLabel.trim() : "";
    if (label) return { id: null, text: null, label };
    if (f.tag !== HOST_COMPONENT) continue;
    if (!text) {
      const content = /Text$/.test(String(f.type ?? "")) ? textContent(f) : p.accessible ? accessibleContent(f) : "";
      if (content) text = content;
    }
    // A pressable: its content names it.
    if (p.accessible === true && text) break;
    fiber = f;
  }
  return { id: null, text, label: null };
}

/** Whether a text is the one asked for, as Maestro has it: all of it, in any case, as it is or as a regular expression (`expression`, when that is written otherwise). */
export function sameText(wanted: string, expression = wanted): (v: unknown) => boolean {
  const plain = wanted.trim().toLowerCase();
  let pattern: RegExp | null = null;
  try {
    pattern = new RegExp(`^(?:${expression.trim()})$`, "is");
  } catch {
    // Not one: "Total (2" is only a text.
  }
  return (v) => typeof v === "string" && (v.trim().toLowerCase() === plain || pattern?.test(v.trim()) === true);
}

/** Where the first visible element with this test id, accessible label or text is (fractions of the screen). */
export async function findElement(global: any, query: { text?: string; pattern?: string; id?: string }) {
  const root = rootHostInstance(global);
  const size = root ? await measureRoot(root) : null;
  if (!size || size.width === 0) return null;
  const same = sameText(query.id || query.text!, query.id || query.pattern);
  const matches = (f: AnyFiber) => {
    const p = f.memoizedProps ?? {};
    if (query.id) return same(p.testID);
    if (same(p.accessibilityLabel)) return true;
    if (/Text$/.test(String(f.type ?? "")) && same(textContent(f))) return true;
    if (/TextInput/.test(String(f.type ?? "")) && (same(p.placeholder) || same(p.value))) return true;
    return false;
  };
  for (const r of fiberRoots(global)) {
    const stack: AnyFiber[] = r.current ? [r.current] : [];
    while (stack.length > 0) {
      const f = stack.pop()!;
      if (f.tag === HOST_COMPONENT && matches(f)) {
        const box: Box | null = hostBox(global, f);
        const style = flattenStyle(f.memoizedProps?.style);
        if (box && box.width > 0 && box.height > 0 && style.display !== "none" && box.y + box.height > 0 && box.y < size.height) {
          return { x: (box.x + box.width / 2) / size.width, y: (box.y + box.height / 2) / size.height, frame: box };
        }
      }
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (f.child) stack.push(f.child as AnyFiber);
    }
  }
  return null;
}

export function installTesting(runtime: Runtime, global: any) {
  runtime.register("describeAt", (args: { x: number; y: number }) => describeAt(global, args.x, args.y));
  runtime.register("findElement", (args: { text?: string; pattern?: string; id?: string }) => findElement(global, args));
  runtime.register("localNotification", (args: { title: string; body: string; data?: Record<string, unknown> }) => localNotification(global, args));
}

/**
 * A notification delivered inside the app through expo-notifications (as a push would be on a
 * device: the app's received listeners run). For emulators, which cannot receive real pushes.
 */
export async function localNotification(global: any, args: { title: string; body: string; data?: Record<string, unknown> }) {
  let api: any = null;
  for (const exports of metroModules(global, /expo-notifications\/(src|build)\/(index|scheduleNotificationAsync)/)) {
    const candidate = exports?.scheduleNotificationAsync ? exports : exports?.default;
    if (typeof candidate?.scheduleNotificationAsync === "function") {
      api = candidate;
      break;
    }
  }
  if (!api) return { ok: false, reason: "expo-notifications is not in the app" };
  const id = await api.scheduleNotificationAsync({ content: { title: args.title, body: args.body, data: args.data ?? {} }, trigger: null });
  return { ok: true, id };
}
