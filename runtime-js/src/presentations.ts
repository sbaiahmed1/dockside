import type { Runtime } from "./bridge";
import { type Fiber, hostBox, HOST_COMPONENT, HOST_TEXT } from "./fiber";
import { isDevOverlay, isInactiveScreen, selectedTabOf } from "./a11y";
import { describeChain, type InspectedItem, offsetOf, type Rect, rootFiberOf, rootHostInstances, measureRoot } from "./inspector";
import { fiberOf } from "./tree";

/**
 * Native UI the app opens from JavaScript: an alert or an action sheet has no React view, so the
 * inspector finds it in the native tree and names the call that opened it.
 */
export interface Presentation {
  /** The call, e.g. Alert.alert. */
  kind: string;
  /** The texts it shows (title, message, buttons): how it is recognised in the native tree. */
  texts: string[];
  /** The JavaScript stack of the call. */
  stack: string;
  /** One of its buttons was pressed, or the native tree stopped showing it: it is gone. */
  dismissed?: boolean;
  /** The native tree showed it once. */
  seen?: boolean;
  /**
   * How many native labels it may show besides its texts: the buttons iOS adds itself, in its own
   * language. 1 by default (an alert's OK); 2 for a prompt without buttons (OK and Cancel).
   */
  extra?: number;
}

interface Target {
  path: string;
  method: string;
  kind: string;
  texts: (args: any[]) => unknown[];
}

const TARGETS: Target[] = [
  {
    path: "Libraries/Alert/Alert.js", method: "alert", kind: "Alert.alert",
    texts: (a) => [a[0], a[1], ...(Array.isArray(a[2]) ? a[2].map((b: any) => b?.text) : [])],
  },
  {
    path: "Libraries/Alert/Alert.js", method: "prompt", kind: "Alert.prompt",
    texts: (a) => [a[0], a[1], ...(Array.isArray(a[2]) ? a[2].map((b: any) => b?.text) : [])],
  },
  {
    path: "Libraries/ActionSheetIOS/ActionSheetIOS.js", method: "showActionSheetWithOptions", kind: "ActionSheetIOS.showActionSheetWithOptions",
    texts: (a) => [a[0]?.title, a[0]?.message, ...(Array.isArray(a[0]?.options) ? a[0].options : [])],
  },
];

const KEPT = 10;

/** Recent presentations, newest last. */
export function presentations(global: any): Presentation[] {
  return (global.__DOCKSIDE_PRESENTATIONS__ ??= []);
}

/**
 * Loads a module of Metro's registry by its path (development builds keep it), initializing it when
 * nothing required it yet: with inline requires, Alert is loaded on its first call, too late to wrap.
 */
function requireByPath(global: any, path: string): any {
  const metro = global.__r;
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  if (!modules) return null;
  const entries: [any, any][] = typeof modules.entries === "function" ? Array.from(modules.entries()) : Object.entries(modules);
  for (const [id, mod] of entries) {
    if (typeof mod?.verboseName !== "string" || !mod.verboseName.endsWith(path)) continue;
    try {
      const exports = mod.isInitialized ? mod.publicModule?.exports : metro(Number(id));
      return exports?.default ?? exports;
    } catch {
      return null;
    }
  }
  return null;
}

/** The app runs on iOS: Metro registered React Native's iOS Platform module. */
function isIOS(global: any): boolean {
  if (typeof global.__DOCKSIDE_IOS__ === "boolean") return global.__DOCKSIDE_IOS__;
  const modules = typeof global.__r?.getModules === "function" ? global.__r.getModules() : null;
  if (!modules) return false;
  const all: any[] = typeof modules.values === "function" ? Array.from(modules.values()) : Object.values(modules);
  return (global.__DOCKSIDE_IOS__ = all.some((m) => typeof m?.verboseName === "string" && m.verboseName.endsWith("Utilities/Platform.ios.js")));
}

/** The buttons iOS adds to the call: a prompt without buttons, unless of type "default", gets OK and Cancel. */
function defaultButtons(target: Target, args: any[]): number {
  if (target.kind !== "Alert.prompt" || Array.isArray(args[2])) return 1;
  return (args[3] ?? "plain-text") === "default" ? 1 : 2;
}

/** The call's arguments with its buttons (or action sheet callback) also marking [presentation] dismissed. */
function markDismissal(global: any, target: Target, args: any[], presentation: Presentation): any[] {
  const done = () => {
    presentation.dismissed = true;
  };
  const copy = args.slice();
  const alert = target.kind.startsWith("Alert.");
  // A cancelable Android alert closed by back or a tap outside calls only options.onDismiss.
  if (target.kind === "Alert.alert" && copy[3] && typeof copy[3] === "object") {
    const dismiss = copy[3].onDismiss;
    copy[3] = { ...copy[3], onDismiss: (...a: any[]) => { done(); return typeof dismiss === "function" ? dismiss(...a) : undefined; } };
  }
  // No buttons: iOS adds its own OK (key 0). A last button without text is not drawn but keeps its
  // callback, so this one is that OK; Android shows its "OK" for it too, so a missing list is safe.
  // An empty list is not: Android then shows no button at all.
  if (alert && (copy[2] == null || (Array.isArray(copy[2]) && copy[2].length === 0 && isIOS(global)))) {
    copy[2] = [{ onPress: done }];
  } else if (alert && typeof copy[2] === "function") {
    const callback = copy[2];
    copy[2] = (...a: any[]) => { done(); return callback(...a); };
  } else if (alert && Array.isArray(copy[2])) {
    copy[2] = copy[2].map((button: any) => {
      if (!button || typeof button !== "object") return button;
      const press = button.onPress;
      return { ...button, onPress: (...a: any[]) => { done(); return typeof press === "function" ? press(...a) : undefined; } };
    });
  } else if (target.kind.startsWith("ActionSheetIOS.") && typeof copy[1] === "function") {
    const callback = copy[1];
    copy[1] = (...a: any[]) => { done(); return callback(...a); };
  }
  return copy;
}

/**
 * Wraps one call. Its own function, not a loop body: Hermes shares a loop's `const` between iterations,
 * so wrappers made in the loop would all call the last original.
 */
function wrap(global: any, target: Target): boolean {
  const owner = requireByPath(global, target.path);
  const original = owner?.[target.method];
  if (typeof original !== "function") return false;
  if (original.__docksideWrapped) return true;
  const wrapper = function (this: any, ...args: any[]) {
    // On iOS Alert.alert calls Alert.prompt: the outer call is the one the app made.
    if (global.__DOCKSIDE_PRESENTING__) return original.apply(this, args);
    try {
      const list = presentations(global);
      const texts = target.texts(args).filter((t): t is string => typeof t === "string" && t.trim() !== "");
      const presentation: Presentation = { kind: target.kind, texts, stack: new Error().stack ?? "", extra: defaultButtons(target, args) };
      list.push(presentation);
      if (list.length > KEPT) list.splice(0, list.length - KEPT);
      args = markDismissal(global, target, args, presentation);
    } catch {
      // never break the app's call
    }
    global.__DOCKSIDE_PRESENTING__ = true;
    try {
      return original.apply(this, args);
    } finally {
      global.__DOCKSIDE_PRESENTING__ = false;
    }
  };
  (wrapper as any).__docksideWrapped = true;
  owner[target.method] = wrapper;
  return true;
}

/** Wraps the calls that open native UI, to remember where each was opened. */
export function wrapPresenters(global: any): number {
  let wrapped = 0;
  for (let i = 0; i < TARGETS.length; i++) if (wrap(global, TARGETS[i])) wrapped++;
  return wrapped;
}

/**
 * The newest presentation on screen, not dismissed: all its texts are among [labels] (the native
 * elements' labels; iOS exposes only the alert while it is up) and hardly anything else is, [label]
 * (the element pointed at) one of them. Shared texts are not enough: "Cancel" outlives its alert.
 */
export function presentationShowing(global: any, labels: string[], label?: string): Presentation | null {
  const shown = new Set(labels.map((l) => l.trim()).filter((l) => l !== ""));
  const list = presentations(global);
  let found: Presentation | null = null;
  for (let i = list.length - 1; i >= 0; i--) {
    const presentation = list[i];
    if (presentation.dismissed) continue;
    const texts = presentation.texts.map((t) => t.trim());
    const up = isUp(texts, shown, presentation.extra ?? 1);
    // A button we could not wrap (a prompt's own Cancel) closes it unseen by us: once shown, a tree
    // without it means it is gone. An empty tree says nothing (no read).
    if (up) presentation.seen = true;
    else if (presentation.seen && shown.size > 0) presentation.dismissed = true;
    if (!up || found) continue;
    if (label !== undefined && !texts.includes(label.trim())) continue;
    found = presentation;
  }
  return found;
}

/**
 * All [texts] are in [shown], and the tree is theirs alone: a screen that merely shows an alert's title
 * (an alert "Video", then a "Video" heading) lists many other labels. Up to [extra] more are allowed:
 * the buttons iOS adds itself, whose localized text is not known here.
 */
function isUp(texts: string[], shown: Set<string>, extra: number): boolean {
  if (texts.length === 0 || !texts.every((t) => shown.has(t))) return false;
  let others = 0;
  for (const l of shown) if (!texts.includes(l)) others++;
  return others <= extra;
}

/** Native menus declared in React (Expo UI, @react-native-menu/menu, react-native-ios-context-menu, zeego). */
// Expo UI names its hosts ViewManagerAdapter_ExpoUI_MenuView_1: a suffix may follow.
const MENU = /Menu(View)?(_\d+)?$|ContextMenu|MenuButton/;

function iou(a: Rect, b: Rect): number {
  const w = Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x);
  const h = Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y);
  if (w <= 0 || h <= 0) return 0;
  const inter = w * h;
  return inter / (a.width * a.height + b.width * b.height - inter);
}

function gap(a: Rect, b: Rect): number {
  const dx = Math.max(0, a.x - (b.x + b.width), b.x - (a.x + a.width));
  const dy = Math.max(0, a.y - (b.y + b.height), b.y - (a.y + a.height));
  return Math.hypot(dx, dy);
}

function textOf(fiber: Fiber): string {
  let out = "";
  const visit = (f: Fiber | null) => {
    for (let n = f; n; n = n.sibling) {
      if (n.tag === HOST_TEXT && (typeof n.memoizedProps === "string" || typeof n.memoizedProps === "number")) out += String(n.memoizedProps);
      visit(n.child);
    }
  };
  visit(fiber.child);
  return out.trim();
}

/** Every host view of the screens shown now, with its frame on the screen. */
function shownHosts(global: any, rootFiber: Fiber, size: { width: number; height: number }, each: (fiber: Fiber, frame: Rect) => void) {
  const visit = (first: Fiber | null, tab: string | null) => {
    for (let node = first; node; node = node.sibling) {
      if (isInactiveScreen(node as any, tab) || isDevOverlay(node as any)) continue;
      if (node.tag === HOST_COMPONENT) {
        const box = hostBox(global, node);
        if (box && (box.width > 0 || box.height > 0)) {
          const offset = offsetOf(global, node, size);
          each(node, { x: box.x + offset.x, y: box.y + offset.y, width: box.width, height: box.height });
        }
      }
      visit(node.child, selectedTabOf(node as any) ?? tab);
    }
  };
  visit(rootFiber.child, null);
}

export interface NativeAtArgs {
  /** The labels of every native element on screen. */
  labels: string[];
  /**
   * The bounds of an open native menu, in fractions of the screen, with the full-screen layer that
   * dismisses it; absent when none is open. A React sheet's backdrop looks the same: then no menu is open.
   */
  menu?: { x: number; y: number; width: number; height: number; backdrop?: { x: number; y: number; width: number; height: number; label: string } };
  /**
   * The native element under the pointer, in fractions of the screen, when the React answer does not
   * fit it: is a React view that element?
   */
  element?: { x: number; y: number; width: number; height: number; label: string };
  /**
   * The React view found under the pointer (its component id), when it lies within [element]: it
   * stands for the element only if it, or an ancestor still within it, says the element's label.
   */
  inside?: number;
}

export interface NativeAtResult {
  /** A modal native UI is up (an alert the app opened, an open native menu): it alone can be inspected. */
  modal: boolean;
  /** A React view is the element: the React inspection stands. */
  react: boolean;
  /** False when the full-screen layer taken for a native menu's is a React view (a sheet's backdrop). */
  menu?: boolean;
  /** What opened the native UI: the call, or the React component that declares the native menu. */
  items: (InspectedItem & { stack?: string })[];
}

function presenter(p: Presentation): InspectedItem & { stack: string } {
  const title = p.texts[0];
  return { name: title ? `${p.kind}("${title}")` : p.kind, host: false, stack: p.stack };
}

/**
 * Whether native UI is in front at the pointer, and what presented it. A modal one (an alert the app
 * opened, a native menu) takes the whole inspection while it is up, as it takes VoiceOver's: what is
 * behind it is not inspected until it is dismissed. Otherwise a native element under the pointer (a
 * header button, a tab) is told apart from a React view at the same place.
 */
export async function nativeAt(global: any, args: NativeAtArgs): Promise<NativeAtResult> {
  const none: NativeAtResult = { modal: false, react: false, items: [] };
  // iOS exposes only the alert while it is up: all its texts are there.
  const alert = presentationShowing(global, args.labels ?? []);
  if (alert) return { modal: true, react: false, items: [presenter(alert)] };
  if (!args.menu && !args.element) return none;

  const hook = global.__REACT_DEVTOOLS_GLOBAL_HOOK__;
  const root = rootHostInstances(global)[0];
  const size = root ? await measureRoot(root) : null;
  if (!hook || !root || !size || size.width === 0) return { ...none, modal: !!args.menu };
  const scale = (r: { x: number; y: number; width: number; height: number }): Rect =>
    ({ x: r.x * size.width, y: r.y * size.height, width: r.width * size.width, height: r.height * size.height });
  // The tree of the root measured: an older root can stay registered after the app mounts again.
  const rootFiber = rootFiberOf(global, root);
  if (!rootFiber) return { ...none, modal: !!args.menu };

  let menuOpen = !!args.menu;
  if (args.menu?.backdrop) {
    const backdrop = scale(args.menu.backdrop);
    const label = (args.menu.backdrop.label ?? "").trim();
    shownHosts(global, rootFiber, size, (fiber, frame) => {
      if (menuOpen && iou(frame, backdrop) >= 0.8 && labelled(fiber, label)) menuOpen = false;
    });
  }
  if (args.menu && menuOpen) {
    // A menu opens next to what declared it.
    const popup = scale(args.menu);
    let menu: { fiber: Fiber; gap: number } | null = null;
    shownHosts(global, rootFiber, size, (fiber, frame) => {
      if (!MENU.test(String(fiber.type ?? ""))) return;
      const d = gap(frame, popup);
      if (!menu || d < menu.gap) menu = { fiber, gap: d };
    });
    const found = menu as { fiber: Fiber; gap: number } | null;
    return { modal: true, react: false, items: found && found.gap <= size.height * 0.1 ? describeChain(found.fiber) : [] };
  }

  if (!args.element) return { modal: false, react: false, menu: false, items: [] };
  const element = args.element;
  const target = scale(element);
  const label = (element.label ?? "").trim();
  if (args.inside !== undefined && insideSays(global, args.inside, target, size, label)) {
    return { modal: false, react: true, items: [] };
  }
  let react = false;
  shownHosts(global, rootFiber, size, (fiber, frame) => {
    if (react || frame.width <= 0 || frame.height <= 0) return;
    if (iou(frame, target) >= 0.5 && saysLabel(fiber, label)) react = true;
  });
  return args.menu ? { modal: false, react, menu: false, items: [] } : { modal: false, react, items: [] };
}

/**
 * Whether the React view [id], or one of its host ancestors still within [target], says [label]: a
 * text behind a translucent native tab is within the tab's frame but says something else.
 */
function insideSays(global: any, id: number, target: Rect, size: { width: number; height: number }, label: string): boolean {
  let fiber = fiberOf(global, id) as Fiber | null;
  while (fiber) {
    if (fiber.tag === HOST_COMPONENT) {
      const box = hostBox(global, fiber);
      if (!box) return false;
      const offset = offsetOf(global, fiber, size);
      const frame = { x: box.x + offset.x, y: box.y + offset.y, width: box.width, height: box.height };
      const w = Math.min(frame.x + frame.width, target.x + target.width) - Math.max(frame.x, target.x);
      const h = Math.min(frame.y + frame.height, target.y + target.height) - Math.max(frame.y, target.y);
      const area = frame.width * frame.height;
      if (w <= 0 || h <= 0 || area <= 0 || w * h < 0.8 * area) return false;
      if (says(fiber) !== "" && saysLabel(fiber, label)) return true;
    }
    fiber = fiber.return;
  }
  return false;
}

/** What a view says, normalized: its accessibility label and its texts. */
function says(fiber: Fiber): string {
  const props: any = fiber.memoizedProps ?? {};
  return normalize([props.accessibilityLabel, props["aria-label"], textOf(fiber)].filter((t) => typeof t === "string").join(" "));
}

/** Whether a view's own accessibility label is [label] (a React sheet's backdrop is labelled so). */
function labelled(fiber: Fiber, label: string): boolean {
  const props: any = fiber.memoizedProps ?? {};
  const own = props.accessibilityLabel ?? props["aria-label"];
  return label !== "" && typeof own === "string" && normalize(own) === normalize(label);
}

// Icon fonts draw private-use characters: they say nothing.
const normalize = (s: string) => s.toLowerCase().replace(/[\s\p{P}\p{S}\p{Co}\p{Cf}]/gu, "");

/**
 * Whether a React view can be the native element labelled [label]: its texts and accessibility label
 * say it (each part of a grouped label, which iOS joins with commas). A view that says nothing (an icon,
 * an image) is judged by its frame alone.
 */
export function saysLabel(fiber: Fiber, label: string): boolean {
  if (label === "") return true;
  const hay = says(fiber);
  if (hay === "") return true;
  return label.split(/,\s*/).map(normalize).filter((p) => p !== "").every((p) => hay.includes(p));
}

export function installPresentations(runtime: Runtime, global: any) {
  wrapPresenters(global);
  runtime.register("nativeAt", async (args: NativeAtArgs) => {
    wrapPresenters(global);
    return nativeAt(global, args);
  });
}
