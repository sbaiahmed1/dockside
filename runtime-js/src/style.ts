import { flattenStyle, ownership } from "./a11y";
import type { Runtime } from "./bridge";
import { displayName, type Fiber, firstHostFiber, HOST_COMPONENT, renderers } from "./fiber";
import { fiberOf, idOf } from "./tree";

/**
 * Live style editing: a view's style is changed on the device (React DevTools' overrideProps on its
 * native view's fiber) until the code is changed or the parent renders again.
 */

/** Each edited view's style as the app gave it, and the properties changed from the IDE. */
const originals = new Map<number, unknown>();
const overrides = new Map<number, Record<string, unknown>>();

/** The native view a component draws (itself when it is one). */
function hostOf(global: any, id: number): Fiber | null {
  const fiber = fiberOf(global, id) as Fiber | null;
  if (!fiber) return null;
  return fiber.tag === HOST_COMPONENT ? fiber : firstHostFiber(fiber);
}

/** "12" → 12, "true" → true, JSON arrays and objects (transforms) parsed; anything else stays a string. */
export function parseStyleValue(text: string): unknown {
  const t = text.trim();
  if (t === "") return undefined;
  if (/^-?\d+(\.\d+)?$/.test(t)) return Number(t);
  if (t === "true" || t === "false") return t === "true";
  if (t === "null") return null;
  if (/^[[{]/.test(t)) {
    try {
      return JSON.parse(t);
    } catch {
      return t;
    }
  }
  return t.replace(/^['"](.*)['"]$/, "$1");
}

export function styleGet(global: any, id: number) {
  const host = hostOf(global, id);
  if (!host) return null;
  const hostId = idOf(host as any);
  const original = originals.has(hostId) ? originals.get(hostId) : (host as any).memoizedProps?.style;
  const { owners, site } = ownership(host as any);
  return {
    hostId,
    element: displayName(host),
    style: flattenStyle(original),
    overrides: overrides.get(hostId) ?? {},
    owners,
    site,
  };
}

/** Sets one style property of the view (value null: back to the app's own value). */
export function styleSet(global: any, args: { id: number; prop: string; value: string | null }) {
  const host = hostOf(global, args.id);
  if (!host) return false;
  const hostId = idOf(host as any);
  if (!originals.has(hostId)) originals.set(hostId, (host as any).memoizedProps?.style);
  const changed = { ...(overrides.get(hostId) ?? {}) };
  const value = args.value === null ? undefined : parseStyleValue(args.value);
  if (value === undefined) delete changed[args.prop];
  else changed[args.prop] = value;
  overrides.set(hostId, changed);
  const style = Object.keys(changed).length > 0 ? [originals.get(hostId), changed] : originals.get(hostId);
  for (const r of renderers(global)) {
    if (typeof r?.overrideProps !== "function") continue;
    try {
      r.overrideProps(host, ["style"], style);
      return true;
    } catch {
      // another renderer's fiber
    }
  }
  return false;
}

export function installStyle(runtime: Runtime, global: any) {
  runtime.register("styleGet", (args: { id: number }) => styleGet(global, args.id));
  runtime.register("styleSet", (args: { id: number; prop: string; value: string | null }) => styleSet(global, args));
}
