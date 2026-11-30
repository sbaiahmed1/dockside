import type { Runtime } from "./bridge";
import { type Box, creationSite, type CreationSite, devtoolsHook, displayName, type Fiber, fiberRoots, firstHostFiber, HOST_COMPONENT, HOST_TEXT, hostBox } from "./fiber";
import { rootHostInstance, viewDataAt } from "./inspector";
import { fiberOf, idOf } from "./tree";

type AnyFiber = Fiber & { tag: number; memoizedProps?: any };

export type Severity = "error" | "warning" | "info";

export interface A11yIssue {
  rule:
    | "missing-label" | "label-in-name" | "missing-role" | "missing-state" | "nested-interactive" | "hidden-interactive"
    | "uninformative-label" | "role-in-label" | "hint-repeats-label" | "duplicate-announcement" | "heading-not-marked"
    | "input-label" | "placeholder-label" | "target-size" | "small-target" | "low-contrast" | "non-text-contrast"
    | "no-font-scaling" | "max-font-scale" | "image-label" | "reading-order"
    | "text-not-scaling" | "text-clipped" | "text-truncated" | "text-overlap" | "content-offscreen"
    | "inline-link" | "touch-only" | "gesture-only" | "overlay-not-modal" | "status-not-announced" | "screen-title"
    | "input-purpose" | "error-colour-only" | "error-not-announced"
    | "video-captions" | "moving-content" | "flashing" | "reduce-motion" | "keyboard-unreachable" | "focus-not-moved" | "adjustable-no-actions" | "link-colour-only" | "message-too-fast"
    | "pointer-down" | "motion-actuation" | "audio-autoplay" | "text-spacing" | "rtl-not-mirrored" | "rtl-icon";
  severity: Severity;
  message: string;
  /** Tree id of the host view, and of the closest components that created it. */
  id: number;
  owners: Array<{ id: number; name: string }>;
  element: string;
  frame: Box | null;
  /** Where the element was created in the closest owning component (e.g. the `<Button>` line). */
  site: CreationSite;
}

const INTERACTIVE_ROLES = new Set(["button", "link", "checkbox", "radio", "switch", "tab", "menuitem", "togglebutton", "imagebutton", "search", "combobox", "slider", "adjustable"]);
/** React Native building blocks: an issue is reported against the component that used them. */
const PRIMITIVES = new Set([
  "View", "Text", "Image", "Pressable", "TouchableOpacity", "TouchableHighlight", "TouchableWithoutFeedback", "TouchableNativeFeedback",
  "Button", "ScrollView", "AnimatedComponent", "Animated(View)", "Animated(Text)", "ForwardRef", "Memo", "Anonymous",
  // Library building blocks: the issue belongs to the screen that uses them.
  "ImageBackground", "VideoView", "Video", "ReactVideo", "SymbolView",
]);

// ---- Styles and colors ----

export function flattenStyle(style: any): Record<string, any> {
  if (!style) return {};
  if (Array.isArray(style)) return style.reduce((acc, s) => Object.assign(acc, flattenStyle(s)), {} as Record<string, any>);
  return typeof style === "object" ? style : {};
}

const NAMED: Record<string, string> = {
  white: "#ffffff", black: "#000000", red: "#ff0000", green: "#008000", blue: "#0000ff", gray: "#808080", grey: "#808080",
  lightgray: "#d3d3d3", lightgrey: "#d3d3d3", darkgray: "#a9a9a9", darkgrey: "#a9a9a9", silver: "#c0c0c0", yellow: "#ffff00",
  orange: "#ffa500", purple: "#800080", transparent: "#00000000",
};

/** [r, g, b, a] in 0..255 (alpha 0..1), or null for colors that cannot be judged (platform colors). */
export function parseColor(value: any): [number, number, number, number] | null {
  if (typeof value === "number") {
    // Processed colors are 0xAARRGGBB.
    const n = value >>> 0;
    return [(n >>> 16) & 255, (n >>> 8) & 255, n & 255, ((n >>> 24) & 255) / 255];
  }
  if (typeof value !== "string") return null;
  let text = value.trim().toLowerCase();
  if (NAMED[text]) text = NAMED[text];
  const hex = /^#([0-9a-f]{3,8})$/.exec(text);
  if (hex) {
    let h = hex[1];
    if (h.length === 3 || h.length === 4) h = h.split("").map((c) => c + c).join("");
    if (h.length !== 6 && h.length !== 8) return null;
    const a = h.length === 8 ? parseInt(h.slice(6, 8), 16) / 255 : 1;
    return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16), a];
  }
  const rgb = /^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+)\s*)?\)$/.exec(text);
  if (rgb) return [Number(rgb[1]), Number(rgb[2]), Number(rgb[3]), rgb[4] === undefined ? 1 : Number(rgb[4])];
  return null;
}

function luminance([r, g, b]: [number, number, number, number]): number {
  const channel = (c: number) => {
    const s = c / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  };
  return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b);
}

/** WCAG contrast ratio between two opaque colors. */
export function contrastRatio(a: [number, number, number, number], b: [number, number, number, number]): number {
  const [l1, l2] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (l1 + 0.05) / (l2 + 0.05);
}

// ---- Tree helpers ----

export function textContent(fiber: AnyFiber, limit = 200): string {
  let text = "";
  const stack: AnyFiber[] = fiber.child ? [fiber.child as AnyFiber] : [];
  while (stack.length > 0 && text.length < limit) {
    const node = stack.pop()!;
    if (node.tag === HOST_TEXT && typeof node.memoizedProps === "string") text += node.memoizedProps;
    if (node.sibling) stack.push(node.sibling as AnyFiber);
    if (node.child) stack.push(node.child as AnyFiber);
  }
  return text.trim();
}

function isPrimitive(name: string) {
  return PRIMITIVES.has(name) || name.startsWith("Animated") || /VideoView$/.test(name);
}

/**
 * The closest components (outside React Native's building blocks) that created a fiber, and where
 * the first of them created the element: for a button's native view, the `<Button>` in the screen.
 */
export function ownership(fiber: AnyFiber): { owners: Array<{ id: number; name: string }>; site: CreationSite } {
  const out: Array<{ id: number; name: string }> = [];
  let site: CreationSite | null = null;
  let created: AnyFiber = fiber;
  for (let owner = fiber._debugOwner as AnyFiber | null | undefined; owner && out.length < 4; owner = owner._debugOwner as AnyFiber | null) {
    const name = displayName(owner);
    if (isPrimitive(name)) {
      if (!site) created = owner;
      continue;
    }
    if (!site) site = creationSite(created);
    out.push({ id: idOf(owner as any), name });
  }
  return { owners: out, site: site ?? creationSite(fiber) };
}

function isInteractive(props: any, type: string): boolean {
  if (!props || /ScrollView|RecyclerView|FlatList/i.test(type)) return false;
  const role = props.accessibilityRole ?? props.role;
  if (role && INTERACTIVE_ROLES.has(role)) return true;
  return props.accessible === true && (typeof props.onResponderRelease === "function" || typeof props.onClick === "function" || typeof props.onPress === "function");
}

/** Hidden from screen readers, with everything inside (still visible on screen). */
function hidesSubtree(props: any): boolean {
  return props?.accessibilityElementsHidden === true || props?.["aria-hidden"] === true || props?.importantForAccessibility === "no-hide-descendants";
}

/**
 * Not a separate screen-reader element: part of an accessible parent (a Button's text) or
 * explicitly ignored. Its looks still matter.
 */
function notOwnElement(props: any): boolean {
  return props?.accessible === false || props?.importantForAccessibility === "no";
}

function label(props: any): string {
  return String(props?.accessibilityLabel ?? props?.["aria-label"] ?? "").trim();
}

function backgroundBehind(fiber: AnyFiber): [number, number, number, number] | null {
  return backgroundSource(fiber).color;
}

/** The closest opaque background behind a view, and the view that paints it (null colour: unknown or translucent). */
function backgroundSource(fiber: AnyFiber): { color: [number, number, number, number] | null; view: AnyFiber | null } {
  for (let node = fiber.return as AnyFiber | null; node; node = node.return as AnyFiber | null) {
    if (node.tag !== HOST_COMPONENT) continue;
    const color = parseColor(flattenStyle(node.memoizedProps?.style).backgroundColor);
    if (color && color[3] > 0) return color[3] >= 1 ? { color, view: node } : { color: null, view: node }; // semi-transparent: cannot judge
  }
  return { color: null, view: null };
}

/** Icon fonts (vector icons): their glyphs are graphics, held to 3:1 (WCAG 1.4.11), not 4.5:1. */
const ICON_FONT = /icon|ionicons|material|fontawesome|feather|entypo|octicons|foundation|simple-line|zocial|evilicons|antdesign|symbols/i;

/** Text whose background is only known from the screen: the plugin measures it on the screenshot. */
export interface PixelCheck {
  id: number;
  owners: Array<{ id: number; name: string }>;
  element: string;
  site: CreationSite;
  frame: Box;
  /** The text's colour, [r, g, b, a]. */
  color: [number, number, number, number];
  needed: number;
  text: string;
  /** What is behind it: "image" or "translucent". */
  behind: string;
  icon: boolean;
}

// ---- Screen reader model ----

export type Platform = "ios" | "android";

export interface AuditOptions {
  /** The platform's recommended touch target in density-independent pixels (44 on iOS, 48 on Android). */
  minTarget: number;
  /** Platform whose screen reader is modelled (VoiceOver or TalkBack wording). */
  platform?: Platform;
}

/** EN 301 549 V4.1.1 11.2.5.8 / WCAG 2.2 SC 2.5.8: targets of at least 24 by 24 CSS pixels. */
export const MIN_TARGET_REQUIRED = 24;

/** Whether an accessibility label contains the visible text (WCAG 2.5.3), ignoring case and spacing. */
export function labelContainsText(label: string, visible: string): boolean {
  const norm = (s: string) => s.toLowerCase().replace(/\s+/g, " ").trim();
  return norm(label).includes(norm(visible));
}

/** A stop of the screen reader's focus: what VoiceOver or TalkBack lands on and announces. */
export interface FocusStop {
  /** Position in the screen reader's reading order, from 1. */
  order: number;
  id: number;
  element: string;
  owners: Array<{ id: number; name: string }>;
  frame: Box | null;
  site: CreationSite;
  label: string;
  role: string | null;
  states: string[];
  value: string | null;
  hint: string | null;
  /** The whole announcement, as the platform's screen reader words it. */
  announcement: string;
  interactive: boolean;
}

export interface AuditResult {
  issues: A11yIssue[];
  /** What the screen reader focuses, in order. */
  focus: FocusStop[];
  root: { width: number; height: number } | null;
  checked: number;
  platform: Platform;
  /** The screen has no title (no header title, no heading): the screen-title issue. */
  untitled?: A11yIssue | null;
  /** What the screen contains, to tell which criteria apply (no video: captions do not apply). */
  inventory?: { texts: number; images: number; inputs: number; videos: number; interactive: number };
  /** Text over images or translucent backgrounds, for the plugin to measure on the screenshot. */
  pixelChecks?: PixelCheck[];
}

const ROLE_WORDS: Record<string, { ios: string; android: string }> = {
  button: { ios: "button", android: "Button" },
  link: { ios: "link", android: "Link" },
  header: { ios: "heading", android: "Heading" },
  heading: { ios: "heading", android: "Heading" },
  image: { ios: "image", android: "Image" },
  imagebutton: { ios: "button, image", android: "Button, Image" },
  checkbox: { ios: "checkbox", android: "Checkbox" },
  radio: { ios: "radio button", android: "Radio button" },
  switch: { ios: "switch button", android: "Switch" },
  tab: { ios: "tab", android: "Tab" },
  search: { ios: "search field", android: "Search" },
  adjustable: { ios: "adjustable", android: "Slider" },
  slider: { ios: "adjustable", android: "Slider" },
  menuitem: { ios: "menu item", android: "Menu item" },
  togglebutton: { ios: "toggle button", android: "Toggle button" },
  combobox: { ios: "pop up button", android: "Drop down list" },
  text: { ios: "", android: "" },
  textinput: { ios: "text field", android: "Edit box" },
  alert: { ios: "alert", android: "Alert" },
  progressbar: { ios: "progress", android: "Progress bar" },
  summary: { ios: "", android: "" },
};

/** Words that only say what kind of thing an element is: as a label, they tell nothing. */
const GENERIC_LABELS = new Set([
  "button", "btn", "image", "img", "icon", "picture", "photo", "logo", "link", "click", "click here", "tap", "tap here", "here", "more",
  "read more", "view", "item", "text", "label", "untitled", "placeholder", "graphic", "bouton", "lien", "icône", "icone", "cliquez ici",
]);

const TEXT_INPUT = /TextInput|RCTSinglelineTextInputView|RCTMultilineTextInputView|AndroidTextInput/;
const TOGGLE_ROLES = new Set(["checkbox", "switch", "radio", "togglebutton"]);

function roleOf(props: any): string | null {
  const role = props?.accessibilityRole ?? props?.role;
  return typeof role === "string" && role !== "none" ? role : null;
}

function stateOf(props: any): Record<string, any> {
  const state = { ...(props?.accessibilityState ?? {}) };
  for (const key of ["disabled", "selected", "checked", "busy", "expanded"]) {
    const aria = props?.[`aria-${key}`];
    if (aria !== undefined && state[key] === undefined) state[key] = aria;
  }
  return state;
}

function stateWords(state: Record<string, any>, role: string | null, platform: Platform): string[] {
  const words: string[] = [];
  if (state.selected) words.push("selected");
  if (state.checked === true) words.push(role === "switch" ? (platform === "ios" ? "on" : "On") : platform === "ios" ? "checked" : "Checked");
  if (state.checked === false) words.push(role === "switch" ? (platform === "ios" ? "off" : "Off") : platform === "ios" ? "not checked" : "Not checked");
  if (state.checked === "mixed") words.push(platform === "ios" ? "mixed" : "Partially checked");
  if (state.expanded === true) words.push(platform === "ios" ? "expanded" : "Expanded");
  if (state.expanded === false) words.push(platform === "ios" ? "collapsed" : "Collapsed");
  if (state.busy) words.push(platform === "ios" ? "busy" : "Busy");
  if (state.disabled) words.push(platform === "ios" ? "dimmed" : "Disabled");
  return words;
}

function valueOf(props: any): string | null {
  const value = props?.accessibilityValue;
  if (!value) return null;
  if (typeof value.text === "string" && value.text) return value.text;
  if (typeof value.now === "number") {
    if (typeof value.min === "number" && typeof value.max === "number" && value.max > value.min) {
      return `${Math.round(((value.now - value.min) / (value.max - value.min)) * 100)}%`;
    }
    return String(value.now);
  }
  return null;
}

function isText(type: string): boolean {
  return /Text$/.test(type) && type !== "RCTVirtualText";
}

/**
 * Whether the screen reader stops on a host view by itself: views marked accessible (pressables,
 * grouped views), text, labelled images and text fields. Text differs per platform: VoiceOver skips
 * text marked accessible={false}, while TalkBack reads any text view with text (React Native marks
 * Android text accessible={false} by default) unless importantForAccessibility hides it.
 */
function isFocusable(props: any, type: string, platform: Platform): boolean {
  if (props?.importantForAccessibility === "no") return false;
  if (isText(type)) return platform === "android" || props?.accessible !== false;
  if (props?.accessible === false) return false;
  if (props?.accessible === true) return true;
  if (TEXT_INPUT.test(type)) return true;
  if (/Image/.test(type) && label(props)) return true;
  return false;
}

/**
 * What a screen reader reads for an accessible element without its own label: the text inside it
 * and the accessibility labels of the elements inside it (an icon's label), as iOS and Android
 * compose a group's name.
 */
export function accessibleContent(fiber: AnyFiber, limit = 200): string {
  const parts: string[] = [];
  function walk(node: AnyFiber | null) {
    for (let n = node; n && parts.join(" ").length < limit; n = n.sibling as AnyFiber | null) {
      if (n.tag === HOST_TEXT && typeof n.memoizedProps === "string") {
        parts.push(n.memoizedProps);
        continue;
      }
      if (n.tag === HOST_COMPONENT) {
        const props = n.memoizedProps ?? {};
        if (hidesSubtree(props) || props.importantForAccessibility === "no") continue;
        const own = label(props);
        if (own) {
          parts.push(own);
          continue;
        }
      }
      walk(n.child as AnyFiber | null);
    }
  }
  walk(fiber.child as AnyFiber | null);
  return parts.map((p) => p.trim()).filter(Boolean).join(" ").trim();
}

// ---- Forms ----

/**
 * What a field asks for, recognised from its keyboard, label and placeholder: the autoComplete value
 * to suggest. React Native maps these web-style values to Android's autoComplete and to iOS's
 * textContentType (TextInput.js); only values present in both maps are suggested.
 */
const PURPOSES: [RegExp, string][] = [
  [/e-?mail|courriel/i, "email"],
  [/phone|mobile|t[ée]l[ée]phone|telefon/i, "tel"],
  [/first name|given name|pr[ée]nom|vorname/i, "given-name"],
  [/last name|family name|surname|nom de famille/i, "family-name"],
  [/full name|^name$|your name|^nom$|nom complet/i, "name"],
  [/postal|zip|code postal|postleitzahl/i, "postal-code"],
  [/street|address|adresse/i, "street-address"],
  [/username|user name|identifiant/i, "username"],
  [/one-time|verification code|otp|code de v[ée]rification/i, "one-time-code"],
];

/**
 * The purpose a field should declare, or null. Password fields (secureTextEntry) are recognised by
 * iOS and Android autofill from secure entry itself, so they are not asked to declare it.
 */
export function inputPurpose(props: any): string | null {
  if (props.secureTextEntry === true) return null;
  if (props.keyboardType === "email-address") return "email";
  if (props.keyboardType === "phone-pad") return "tel";
  const words = [label(props), props.placeholder, props.nativeID, props.testID].filter((w) => typeof w === "string").join(" | ");
  for (const [pattern, value] of PURPOSES) if (pattern.test(words)) return value;
  return null;
}

/** A red used for errors: hue around 0°, saturated, neither very dark nor very light. */
export function isErrorColor(color: [number, number, number, number] | null): boolean {
  if (!color || color[3] < 0.5) return false;
  const [r, g, b] = color.map((c, i) => (i < 3 ? c / 255 : c));
  const max = Math.max(r, g, b);
  const min = Math.min(r, g, b);
  const light = (max + min) / 2;
  if (max === min || light < 0.2 || light > 0.75) return false;
  const saturation = (max - min) / (1 - Math.abs(2 * light - 1));
  let hue = max === r ? ((g - b) / (max - min)) % 6 : max === g ? (b - r) / (max - min) + 2 : (r - g) / (max - min) + 4;
  hue = (hue * 60 + 360) % 360;
  return saturation >= 0.45 && (hue >= 340 || hue <= 15);
}

const ERROR_WORDS = /error|invalid|required|must|incorrect|wrong|too short|too long|erreur|invalide|obligatoire|requis|fehler|ung[üu]ltig/i;

const LIVE = new Set(["polite", "assertive"]);

/** Inside a live region or alert: changes are announced by the screen reader. */
function inLiveRegion(fiber: AnyFiber): boolean {
  for (let n: AnyFiber | null = fiber; n; n = n.return as AnyFiber | null) {
    if (n.tag !== HOST_COMPONENT) continue;
    const p = n.memoizedProps ?? {};
    if (LIVE.has(p.accessibilityLiveRegion) || LIVE.has(p["aria-live"])) return true;
    const role = p.accessibilityRole ?? p.role;
    if (role === "alert" || role === "status" || role === "progressbar" || role === "timer") return true;
  }
  return false;
}

// ---- Text changes (status messages) ----

/** Text views whose content changed while they stayed on screen: id -> what changed, and when. */
const changedTexts = new Map<number, { from: string; to: string; at: number }>();
const lastTexts = new Map<number, string>();
/** When each host view was first seen in a commit (ms), to tell what opened after its screen. */
const firstSeen = new Map<number, number>();
/** When the app moved screen reader focus (AccessibilityInfo.sendAccessibilityEvent / setAccessibilityFocus). */
const focusMoves: { at: number; target: number | null }[] = [];
/** Messages on screen (toasts, alerts), and those removed less than five seconds after they appeared. */
interface ShownMessage { id: number; text: string; appeared: number; parent: number | null; owners: Array<{ id: number; name: string }>; site: CreationSite; element: string }
const messages = new Map<number, ShownMessage>();
const quickMessages: Array<ShownMessage & { removed: number }> = [];
/** Why each panel of the last audit was or was not reported (diagnosis). */
let lastPanelNotes: string[] = [];

/** For tests: forget what was recorded. */
export function resetRecords() {
  messages.clear();
  quickMessages.length = 0;
  changedTexts.clear();
  lastTexts.clear();
  firstSeen.clear();
  focusMoves.length = 0;
}

/** Records a focus move by the app (the target's tree id when known). */
export function recordFocusMove(target: number | null, at = Date.now()) {
  focusMoves.push({ at, target });
  if (focusMoves.length > 200) focusMoves.splice(0, focusMoves.length - 200);
}

/** When a host view was first seen (tests set it directly). */
export function markSeen(fiber: AnyFiber, at: number) {
  firstSeen.set(idOf(fiber as any), at);
}

/**
 * Follows the app's focus moves: wraps AccessibilityInfo's sendAccessibilityEvent ('focus') and
 * setAccessibilityFocus, found in Metro's module registry (development builds).
 */
export function trackFocusMoves(global: any) {
  if (global.__DOCKSIDE_FOCUS_TRACKED__) return;
  const metro = global.__r;
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  if (!modules) return;
  let info: any = null;
  modules.forEach((m: any, id: number) => {
    if (info || !/Libraries\/Components\/AccessibilityInfo\/AccessibilityInfo\.js$/.test(m?.verboseName ?? "")) return;
    try {
      const exports = m.isInitialized ? m.publicModule?.exports : metro(id);
      info = exports?.default ?? exports;
    } catch {
      // not loadable
    }
  });
  if (!info || typeof info.setAccessibilityFocus !== "function") return;
  const tagOf = (handle: any): number | null => {
    const fiber = handle?.__internalInstanceHandle;
    return fiber ? idOf(fiber) : null;
  };
  const send = info.sendAccessibilityEvent;
  if (typeof send === "function") {
    info.sendAccessibilityEvent = function (handle: any, eventType: string, ...rest: unknown[]) {
      try {
        if (eventType === "focus") recordFocusMove(tagOf(handle));
      } catch {
        // never interfere with the app
      }
      return send.call(this, handle, eventType, ...rest);
    };
  }
  const setFocus = info.setAccessibilityFocus;
  info.setAccessibilityFocus = function (reactTag: number, ...rest: unknown[]) {
    try {
      recordFocusMove(null);
    } catch {
      // never interfere with the app
    }
    return setFocus.call(this, reactTag, ...rest);
  };
  global.__DOCKSIDE_FOCUS_TRACKED__ = true;
}
/** Records the content of every text view; a text whose content differs from last time has changed. */
export function recordTexts(global: any) {
  const now = Date.now();
  const present = new Set<number>();
  let complete = true;
  let rootSize: { width: number; height: number } | null | undefined;
  for (const r of fiberRoots(global)) {
    const stack: AnyFiber[] = r.current ? [r.current] : [];
    let seen = 0;
    while (stack.length > 0) {
      if (seen >= 5000) {
        complete = false;
        break;
      }
      const f = stack.pop()!;
      seen++;
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (isDevOverlay(f)) continue;
      if (f.tag === HOST_COMPONENT) {
        const id = idOf(f as any);
        present.add(id);
        if (!firstSeen.has(id)) firstSeen.set(id, now);
        if (isText(String(f.type ?? ""))) {
          const content = textContent(f, 120);
          const before = lastTexts.get(id);
          if (before !== undefined && before !== content && content) changedTexts.set(id, { from: before, to: content, at: now });
          lastTexts.set(id, content);
          continue;
        }
        if (!messages.has(id) && messageLike(f)) {
          if (rootSize === undefined) {
            try {
              const r2 = rootHostInstance(global)?.getBoundingClientRect?.();
              rootSize = r2 ? { width: r2.width, height: r2.height } : null;
            } catch {
              rootSize = null;
            }
          }
          const box = hostBox(global, f);
          // A sheet or dialog is closed by people; a message is small.
          const small = !box || !rootSize || box.width * box.height <= 0.3 * rootSize.width * rootSize.height;
          let parent: AnyFiber | null = f.return as AnyFiber | null;
          while (parent && parent.tag !== HOST_COMPONENT) parent = parent.return as AnyFiber | null;
          if (small) {
            const { owners, site } = ownership(f);
            messages.set(id, { id, text: textContent(f, 120), appeared: now, parent: parent ? idOf(parent as any) : null, owners, site, element: displayName(f) });
          }
        }
      }
      if (f.child) stack.push(f.child as AnyFiber);
    }
  }
  // Messages gone while what they were shown in stays: removed on their own (or dismissed).
  if (complete) {
    for (const [id, m] of messages) {
      if (present.has(id)) continue;
      messages.delete(id);
      if (now - m.appeared < 5000 && m.parent !== null && present.has(m.parent)) {
        quickMessages.push({ ...m, removed: now });
        if (quickMessages.length > 20) quickMessages.shift();
      }
    }
  }
  if (lastTexts.size > 20000) lastTexts.clear();
  if (firstSeen.size > 50000) firstSeen.clear();
}

/** A toast, snackbar or alert: text in a live region or alert, or text drawn over the screen. */
function messageLike(f: AnyFiber): boolean {
  const p = f.memoizedProps ?? {};
  const role = p.accessibilityRole ?? p.role;
  const live = LIVE.has(p.accessibilityLiveRegion) || LIVE.has(p["aria-live"]) || role === "alert" || role === "status";
  if (!live && flattenStyle(p.style).position !== "absolute") return false;
  if (textContent(f, 120).trim().length < 2) return false;
  // A loading indicator goes away when loading ends: not a message to read.
  const stack: AnyFiber[] = f.child ? [f.child as AnyFiber] : [];
  for (let n = 0; stack.length > 0 && n < 200; n++) {
    const c = stack.pop()!;
    if (/ActivityIndicator|ProgressBar/.test(displayName(c))) return false;
    if (c.sibling) stack.push(c.sibling as AnyFiber);
    if (c.child) stack.push(c.child as AnyFiber);
  }
  return true;
}

/** Starts following text changes after each React commit (throttled). */
export function watchTextChanges(global: any) {
  if (global.__DOCKSIDE_A11Y_WATCHING__) return;
  global.__DOCKSIDE_A11Y_WATCHING__ = true;
  // For diagnosis from the IDE.
  global.__DOCKSIDE_A11Y_RECORDS__ = { firstSeen, focusMoves, changedTexts, panels: () => lastPanelNotes };
  let pending: unknown = null;
  global.__DOCKSIDE_A11Y_SINK__ = () => {
    if (pending !== null) return;
    pending = setTimeout(() => {
      pending = null;
      try {
        recordTexts(global);
      } catch {
        // never interfere with the app
      }
    }, 300);
  };
  const hook = devtoolsHook(global);
  if (hook && !hook.__docksideA11y) {
    const original = hook.onCommitFiberRoot;
    hook.onCommitFiberRoot = function (this: unknown, ...args: unknown[]) {
      try {
        global.__DOCKSIDE_A11Y_SINK__?.();
      } catch {
        // never interfere with React
      }
      return typeof original === "function" ? original.apply(this, args) : undefined;
    };
    hook.__docksideA11y = true;
  }
  recordTexts(global);
  try {
    trackFocusMoves(global);
  } catch {
    // no module registry (release build)
  }
}

function headingLike(style: Record<string, any>): boolean {
  const size = typeof style.fontSize === "number" ? style.fontSize : 0;
  const bold = style.fontWeight === "bold" || Number(style.fontWeight) >= 600;
  return size >= 28 || (bold && size >= 20);
}

function genericLabel(text: string): boolean {
  const t = text.trim().toLowerCase();
  if (!t) return false;
  if (GENERIC_LABELS.has(t)) return true;
  if (/\.(png|jpe?g|gif|svg|webp|pdf)$/.test(t)) return true; // a file name
  if (/^(ic|img|icon|btn)[_-]/.test(t)) return true; // an asset or test id
  if (/^[\p{P}\p{S}\s]+$/u.test(t)) return true; // only punctuation or symbols ("›", "×", "...")
  return false;
}

function roleWordIn(text: string, role: string | null): boolean {
  if (!role || !["button", "link", "image", "header", "tab", "checkbox", "switch"].includes(role)) return false;
  const words: Record<string, string[]> = {
    button: ["button", "bouton"], link: ["link", "lien"], image: ["image", "picture", "icon"], header: ["heading", "header", "titre"],
    tab: ["tab", "onglet"], checkbox: ["checkbox", "check box", "case à cocher"], switch: ["switch", "toggle"],
  };
  const lower = ` ${text.toLowerCase()} `;
  return words[role].some((w) => lower.includes(` ${w} `) || lower.endsWith(` ${w} `));
}

export function audit(global: any, options: AuditOptions): AuditResult {
  const platform: Platform = options.platform ?? "ios";
  const issues: A11yIssue[] = [];
  const focus: FocusStop[] = [];
  const rootInstance = rootHostInstance(global);
  let root: Box | null = null;
  try {
    const r = rootInstance?.getBoundingClientRect?.();
    if (r) root = { x: 0, y: 0, width: r.width, height: r.height };
  } catch {
    root = null;
  }
  const onScreen = (box: Box | null) =>
    !!box && box.width > 0 && box.height > 0 && (!root || (box.x < root.width && box.y < root.height && box.x + box.width > 0 && box.y + box.height > 0));
  let checked = 0;

  function report(fiber: AnyFiber, rule: A11yIssue["rule"], severity: Severity, message: string, frame: Box | null) {
    if (issues.length >= 300) return;
    const { owners, site } = ownership(fiber);
    issues.push({ rule, severity, message, id: idOf(fiber as any), owners, element: displayName(fiber), frame, site });
  }

  function addStop(node: AnyFiber, props: any, type: string, box: Box | null, interactive: boolean) {
    const given = label(props);
    const isInput = TEXT_INPUT.test(type);
    const text = isInput ? String(props.value ?? props.defaultValue ?? "") : isText(type) ? textContent(node) : accessibleContent(node);
    const role = roleOf(props) ?? (isInput ? "textinput" : /Image/.test(type) ? "image" : null);
    const states = stateWords(stateOf(props), role, platform);
    const value = isInput ? (text || null) : valueOf(props);
    const shownLabel = given || (isInput ? String(props.placeholder ?? "") : text);
    const hint = typeof props.accessibilityHint === "string" && props.accessibilityHint.trim() ? props.accessibilityHint.trim() : null;
    const roleWord = role ? ROLE_WORDS[role]?.[platform] ?? role : "";
    const announcement = [shownLabel, value && value !== shownLabel ? value : null, roleWord || null, ...states, hint].filter(Boolean).join(", ");
    const { owners, site } = ownership(node);
    focus.push({ order: focus.length + 1, id: idOf(node as any), element: displayName(node), owners, frame: box, site, label: shownLabel, role, states, value, hint, announcement, interactive });
  }

  /** Checks an element the screen reader stops on (labels, roles, states, inputs). */
  function checkStop(node: AnyFiber, props: any, type: string, box: Box | null, interactive: boolean) {
    const given = label(props);
    const isInput = TEXT_INPUT.test(type);
    const visible = isInput ? "" : textContent(node);
    const role = roleOf(props);
    // A control with only an icon is named by the icon's label, as screen readers read it.
    const name = given || (isInput ? "" : accessibleContent(node));
    if (interactive && !isInput) {
      if (!name) report(node, "missing-label", "error", "Interactive element has no accessible name (no accessibilityLabel and no text): VoiceOver and TalkBack only announce its role, or nothing.", box);
      if (given && visible && !labelContainsText(given, visible)) {
        report(node, "label-in-name", "error", `accessibilityLabel "${given}" does not contain the visible text "${visible}": voice control users say what they see.`, box);
      }
      if (!role) report(node, "missing-role", "warning", "Interactive element has no accessibilityRole (or role): the screen reader does not say it is a button or link.", box);
    }
    if (role && TOGGLE_ROLES.has(role)) {
      const state = stateOf(props);
      if (state.checked === undefined && role !== "radio") {
        report(node, "missing-state", "error", `Role "${role}" without a checked state (accessibilityState.checked): the screen reader cannot say whether it is on or off.`, box);
      }
      if (role === "radio" && state.checked === undefined && state.selected === undefined) {
        report(node, "missing-state", "error", "Radio button without a checked or selected state: the screen reader cannot say which option is chosen.", box);
      }
    }
    if (role === "tab" && stateOf(props).selected === undefined) {
      report(node, "missing-state", "warning", "Tab without a selected state (accessibilityState.selected): the screen reader cannot say which tab is current.", box);
    }
    // A custom slider: VoiceOver's swipe up/down and TalkBack's volume keys send increment and
    // decrement actions, which the view must declare and handle. Native sliders do it themselves.
    if ((role === "adjustable" || role === "slider" || role === "spinbutton") && /^RCTView$|^View$/.test(type)) {
      const names = Array.isArray(props.accessibilityActions) ? props.accessibilityActions.map((a: any) => a?.name) : [];
      const missing = ["increment", "decrement"].filter((n) => !names.includes(n));
      if (missing.length > 0 || typeof props.onAccessibilityAction !== "function") {
        report(node, "adjustable-no-actions", "error",
          `Adjustable control without ${missing.length > 0 ? `the ${missing.join(" and ")} action${missing.length > 1 ? "s" : ""}` : "an onAccessibilityAction handler"}: VoiceOver (swipe up or down) and TalkBack (volume keys) cannot change its value. Declare accessibilityActions [{name: "increment"}, {name: "decrement"}] and handle them in onAccessibilityAction.`, box);
      }
      const value = props.accessibilityValue ?? {};
      const known = value.now !== undefined || (typeof value.text === "string" && value.text.trim()) || props["aria-valuenow"] !== undefined || props["aria-valuetext"] !== undefined;
      if (!known) {
        report(node, "missing-state", "warning", "Adjustable control without a value (accessibilityValue now/min/max, or text): the screen reader cannot say where it is set.", box);
      }
    }
    if (name && genericLabel(name)) {
      report(node, "uninformative-label", "warning", `"${name}" does not say what the element is for: describe its purpose (e.g. "Delete message").`, box);
    }
    if (given && roleWordIn(given, role)) {
      report(node, "role-in-label", "warning", `The label "${given}" repeats the role, so it is announced twice (e.g. "${given}, ${ROLE_WORDS[role!]?.[platform] ?? role}"). Remove the role word from the label.`, box);
    }
    const hint = typeof props.accessibilityHint === "string" ? props.accessibilityHint.trim() : "";
    if (hint && name && hint.toLowerCase() === name.toLowerCase()) {
      report(node, "hint-repeats-label", "info", "accessibilityHint repeats the label: use the hint for the result of the action (\"Opens the settings\").", box);
    }
    if (isInput) {
      const placeholder = String(props.placeholder ?? "").trim();
      if (!given && !placeholder) {
        report(node, "input-label", "error", "Text field without a label: the screen reader only says \"text field\". Add accessibilityLabel (and a visible label).", box);
      } else if (!given && placeholder) {
        report(node, "placeholder-label", "warning", `Text field labelled only by its placeholder "${placeholder}", which disappears once something is typed. Add a visible label and accessibilityLabel.`, box);
      }
    }
  }

  /** Checks what is seen: target size, text size and contrast, field borders. */
  function checkVisual(node: AnyFiber, props: any, type: string, box: Box, interactive: boolean) {
    if (interactive) {
      const minSide = Math.min(box.width, box.height);
      const slop = props.hitSlop;
      const extra = typeof slop === "number" ? slop * 2 : slop ? Math.min((slop.top ?? 0) + (slop.bottom ?? 0), (slop.left ?? 0) + (slop.right ?? 0)) : 0;
      const size = `${Math.round(box.width)}×${Math.round(box.height)}`;
      if (minSide + extra < MIN_TARGET_REQUIRED) {
        report(node, "target-size", "warning", `Touch target is ${size}; at least ${MIN_TARGET_REQUIRED}×${MIN_TARGET_REQUIRED} is required (extend it with hitSlop or padding).`, box);
      } else if (minSide + extra < options.minTarget) {
        report(node, "small-target", "info", `Touch target is ${size}; the platform guidelines recommend ${options.minTarget}×${options.minTarget}.`, box);
      }
    }
    if (/Text$/.test(type) && type !== "RCTVirtualText") {
      const style = flattenStyle(props.style);
      if (props.allowFontScaling === false) {
        report(node, "no-font-scaling", "error", "allowFontScaling={false}: this text ignores the user's text size setting, so it cannot be enlarged.", box);
      } else if (typeof props.maxFontSizeMultiplier === "number" && props.maxFontSizeMultiplier > 0 && props.maxFontSizeMultiplier < 2) {
        report(node, "max-font-scale", "error", `maxFontSizeMultiplier={${props.maxFontSizeMultiplier}}: this text cannot reach 200% of its size.`, box);
      }
      const color = parseColor(style.color);
      const { color: background, view: backgroundView } = backgroundSource(node);
      const content = textContent(node);
      const icon = typeof style.fontFamily === "string" && ICON_FONT.test(style.fontFamily);
      const size = typeof style.fontSize === "number" ? style.fontSize : 14;
      const bold = style.fontWeight === "bold" || Number(style.fontWeight) >= 700;
      const large = size >= 24 || (bold && size >= 18.66);
      const needed = icon || large ? 3 : 4.5;
      // An image drawn between the background and the text (ImageBackground, a photo under a caption).
      const image = drawnImages.find((img) => covers(img.box, box) && (!backgroundView || isWithin(img.fiber, backgroundView)) && !isWithin(node, img.fiber));
      if (color && color[3] >= 1 && content) {
        if (background && !image) {
          const ratio = contrastRatio(color, background);
          if (ratio < needed) {
            if (icon) report(node, "non-text-contrast", "warning", `The icon has ${ratio.toFixed(2)}:1 contrast with what is behind it; icons need at least 3:1 to be seen.`, box);
            else report(node, "low-contrast", "error", `Text contrast is ${ratio.toFixed(2)}:1; at least ${needed}:1 is needed (WCAG AA${large ? ", large text" : ""}).`, box);
          }
        } else if (pixelChecks.length < 80) {
          const { owners, site } = ownership(node);
          pixelChecks.push({ id: idOf(node as any), owners, element: displayName(node), site, frame: box, color, needed, text: content.slice(0, 40), behind: image ? "image" : "translucent", icon });
        }
      }
    }
    // Icons drawn in one colour (tinted images): graphics people need to see, at least 3:1.
    if (/Image/.test(type)) {
      const tint = parseColor(props.tintColor ?? flattenStyle(props.style).tintColor);
      if (tint && tint[3] >= 1 && (label(props) || insideInteractive(node))) {
        const behind = backgroundBehind(node);
        const ratio = behind ? contrastRatio(tint, behind) : 0;
        if (behind && ratio < 3) report(node, "non-text-contrast", "warning", `The icon's colour has ${ratio.toFixed(2)}:1 contrast with what is behind it; icons need at least 3:1 to be seen.`, box);
      }
      drawnImages.push({ fiber: node, box });
    }
    // Checkboxes, radio buttons and switches drawn as outlines: the outline shows the control and its state.
    const role = roleOf(props);
    if (interactive && role && TOGGLE_ROLES.has(role) && /^RCTView$|^View$/.test(type)) {
      const style = flattenStyle(props.style);
      const width = style.borderWidth ?? 0;
      const border = parseColor(style.borderColor);
      const own = parseColor(style.backgroundColor);
      const behind = backgroundBehind(node);
      if (behind && width > 0 && border && border[3] >= 1) {
        const ratio = contrastRatio(border, behind);
        const fill = own && own[3] >= 1 ? contrastRatio(own, behind) : 1;
        if (ratio < 3 && fill < 3) {
          report(node, "non-text-contrast", "warning", `The ${role}'s outline has ${ratio.toFixed(2)}:1 contrast with what is behind it; at least 3:1 is needed to see the control and its state.`, box);
        }
      }
    }
    if (TEXT_INPUT.test(type)) {
      fields.push({ node, props, box });
      const style = flattenStyle(props.style);
      const border = parseColor(style.borderColor ?? style.borderBottomColor);
      const width = style.borderWidth ?? style.borderBottomWidth ?? 0;
      const own = parseColor(style.backgroundColor);
      const behind = backgroundBehind(node);
      // A field is found by its border, or by its own background against what is behind it.
      const edge = width > 0 && border && border[3] >= 1 ? border : own && own[3] >= 1 ? own : null;
      if (edge && behind) {
        const ratio = contrastRatio(edge, behind);
        if (ratio < 3) report(node, "non-text-contrast", "warning", `The text field's ${width > 0 ? "border" : "background"} has ${ratio.toFixed(2)}:1 contrast with what is behind it; at least 3:1 is needed to see the field.`, box);
      }
    }
  }

  /**
   * Walks host views in the screen reader's order. An accessible element is one stop, read with
   * its content; what is inside it is not reached separately.
   */
  const rootArea = root ? root.width * root.height : 0;
  const drawnImages: { fiber: AnyFiber; box: Box }[] = [];
  const pixelChecks: PixelCheck[] = [];
  /** Players playing sound by themselves, judged once the controls on screen are known. */
  const sounding: { host: AnyFiber; box: Box | null; known: boolean; controls: boolean }[] = [];
  const covers = (outer: Box, inner: Box) => {
    const w = Math.min(outer.x + outer.width, inner.x + inner.width) - Math.max(outer.x, inner.x);
    const h = Math.min(outer.y + outer.height, inner.y + inner.height) - Math.max(outer.y, inner.y);
    return w > 0 && h > 0 && w * h >= 0.5 * inner.width * inner.height;
  };
  const insideInteractive = (f: AnyFiber) => {
    let steps = 0;
    for (let p = f.return as AnyFiber | null; p && steps < 12; p = p.return as AnyFiber | null) {
      if (p.tag !== HOST_COMPONENT) continue;
      steps++;
      if (isInteractive(p.memoizedProps ?? {}, String(p.type ?? ""))) return true;
    }
    return false;
  };
  const fields: { node: AnyFiber; props: any; box: Box }[] = [];
  const inventory = { texts: 0, images: 0, inputs: 0, videos: 0, interactive: 0 };
  const texts: { node: AnyFiber; box: Box; content: string; color: [number, number, number, number] | null; live: boolean }[] = [];
  const overlays: AnyFiber[] = [];
  const panels: { node: AnyFiber; box: Box }[] = [];
  const stopFibers: AnyFiber[] = [];
  let titled = false;

  /** Video players: captions (expo-video reports its subtitle tracks; react-native-video takes textTracks). */
  const checkedVideos = new Set<AnyFiber>();
  function checkVideo(node: AnyFiber) {
    const name = displayName(node);
    if (!/^(VideoView|Video|ReactVideo)$/.test(name)) return;
    const host = firstHostFiber(node as any) as AnyFiber | null;
    // The outermost video component speaks for its native view (inner components wrap the same view).
    if (!host || !/Video/i.test(String(host.type ?? "")) || checkedVideos.has(host)) return;
    checkedVideos.add(host);
    const box = hostBox(global, host);
    if (!onScreen(box)) return;
    const props = node.memoizedProps ?? {};
    const player = props.player;
    if (player && typeof player === "object") {
      let tracks: unknown = null;
      let status: unknown = null;
      try {
        tracks = player.availableSubtitleTracks;
        status = player.status;
        // Sound playing by itself: playing, not muted, audible, and longer than 3 s (or looping).
        const audio = player.availableAudioTracks;
        const long = player.loop === true || !(typeof player.duration === "number" && player.duration > 0 && player.duration <= 3);
        if (player.playing === true && player.muted !== true && !(typeof player.volume === "number" && player.volume <= 0) && long) {
          sounding.push({ host, box, known: Array.isArray(audio) && audio.length > 0, controls: props.nativeControls !== false });
        }
      } catch {
        // a released player
      }
      if (status === "readyToPlay" && Array.isArray(tracks) && tracks.length === 0) {
        report(host, "video-captions", "warning", "This video has no captions or subtitles track. If it has speech or other important sound, add captions (a subtitle track in the video or stream).", box);
      } else if (status !== "readyToPlay") {
        report(host, "video-captions", "info", "This video had not loaded when the audit ran, so its captions could not be checked. Check them manually.", box);
      }
    } else if (!Array.isArray(props.textTracks) || props.textTracks.length === 0) {
      if (props.paused !== true && props.muted !== true && props.volume !== 0 && props.audioOnly !== false) {
        sounding.push({ host, box, known: false, controls: props.controls === true });
      }
      report(host, "video-captions", "warning", "This video is given no textTracks. If it has speech or other important sound, check that the stream carries captions, or add them as textTracks.", box);
    }
  }

  /**
   * A link inside a paragraph told apart from the text around it by its colour only: no underline,
   * weight, style, font, size or background of its own. Touch screens have no hover or focus ring
   * to show it either (WCAG failure F73).
   */
  function checkLinkLooks(span: AnyFiber) {
    const chain: AnyFiber[] = [];
    let paragraph: AnyFiber | null = null;
    for (let f = span.return as AnyFiber | null; f; f = f.return as AnyFiber | null) {
      if (f.tag !== HOST_COMPONENT) continue;
      if (!isText(String(f.type ?? ""))) break;
      chain.unshift(f);
      paragraph = f;
      if (String(f.type) !== "RCTVirtualText") break;
    }
    if (!paragraph) return;
    const spanText = textContent(span);
    if (textContent(paragraph).trim().length <= spanText.trim().length + 2) return; // the whole text is the link
    const base: Record<string, any> = {};
    for (const f of chain) Object.assign(base, flattenStyle(f.memoizedProps?.style));
    const looks = { ...base, ...flattenStyle(span.memoizedProps?.style) };
    const weight = (w: unknown) => (w === "bold" ? 700 : w === "normal" || w === undefined ? 400 : Number(w) || 400);
    const underlined = (d: unknown) => typeof d === "string" && d.includes("underline");
    const cues = [
      underlined(looks.textDecorationLine) !== underlined(base.textDecorationLine),
      Math.abs(weight(looks.fontWeight) - weight(base.fontWeight)) >= 200,
      (looks.fontStyle ?? "normal") !== (base.fontStyle ?? "normal"),
      (looks.fontFamily ?? null) !== (base.fontFamily ?? null),
      typeof looks.fontSize === "number" && typeof base.fontSize === "number" && Math.abs(looks.fontSize - base.fontSize) >= 2,
      looks.backgroundColor !== undefined && looks.backgroundColor !== base.backgroundColor,
    ];
    if (cues.some(Boolean)) return;
    const linkColor = parseColor(looks.color);
    const textColor = parseColor(base.color);
    if (!linkColor || !textColor || (linkColor[0] === textColor[0] && linkColor[1] === textColor[1] && linkColor[2] === textColor[2])) return;
    const ratio = contrastRatio(linkColor, textColor);
    report(span, "link-colour-only", "error",
      `"${spanText.slice(0, 40)}" is told apart from the text around it by its colour only${ratio < 3 ? ` (${ratio.toFixed(1)}:1 against the text)` : ""}: people who cannot see the difference do not know it can be tapped. Underline it (textDecorationLine: "underline") or make it bold.`,
      hostBox(global, paragraph));
  }

  /** Path-based gestures (swipe rows) with no alternative for screen reader users. */
  function checkComposite(node: AnyFiber) {
    checkVideo(node);
    const name = displayName(node);
    // SF Symbols / Material symbols drawn in one colour (expo-symbols).
    if (name === "SymbolView") {
      const tint = parseColor(node.memoizedProps?.tintColor);
      const host = firstHostFiber(node as any) as AnyFiber | null;
      const box = host ? hostBox(global, host) : null;
      if (host && tint && tint[3] >= 1 && onScreen(box) && (label(node.memoizedProps) || insideInteractive(host))) {
        const behind = backgroundBehind(host);
        const ratio = behind ? contrastRatio(tint, behind) : 0;
        if (behind && ratio < 3) report(host, "non-text-contrast", "warning", `The symbol has ${ratio.toFixed(2)}:1 contrast with what is behind it; icons need at least 3:1 to be seen.`, box);
      }
    }
    // The action runs when the finger goes down: people cannot slide off to cancel a wrong touch.
    if (/^(Pressable|Touchable(Opacity|Highlight|WithoutFeedback|NativeFeedback))$/.test(name)) {
      const p = node.memoizedProps ?? {};
      if (typeof p.onPressIn === "function" && typeof p.onPress !== "function" && typeof p.onLongPress !== "function" && p.disabled !== true) {
        const host = firstHostFiber(node as any) as AnyFiber | null;
        const box = host ? hostBox(global, host) : null;
        if (host && onScreen(box)) {
          report(host, "pointer-down", "warning",
            "Acts when the finger goes down (onPressIn) instead of when it is lifted (onPress): people who touch it by mistake cannot slide away to cancel. Use onPress, unless acting on touch down is essential (a piano key).", box);
        }
      }
    }
    if (!/Swipeable|SwipeRow|SwipeListView|SwipeableItem|Draggable|Sortable/.test(name)) return;
    const host = firstHostFiber(node as any) as AnyFiber | null;
    if (!host) return;
    const box = hostBox(global, host);
    if (!onScreen(box)) return;
    let hasActions = false;
    const stack: AnyFiber[] = node.child ? [node.child as AnyFiber] : [];
    while (stack.length > 0 && !hasActions) {
      const f = stack.pop()!;
      if (f.tag === HOST_COMPONENT && Array.isArray(f.memoizedProps?.accessibilityActions) && f.memoizedProps.accessibilityActions.length > 0) hasActions = true;
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (f.child) stack.push(f.child as AnyFiber);
    }
    if (!hasActions) {
      report(host, "gesture-only", "warning", `${name}: its actions are reached by swiping or dragging only. Offer them as accessibilityActions (VoiceOver actions rotor, TalkBack actions menu) or as buttons.`, box);
    }
  }

  function visit(fiber: AnyFiber | null, hidden: boolean, groupedBy: AnyFiber | null, selectedTab: string | null = null) {
    for (let node = fiber; node; node = node.sibling as AnyFiber | null) {
      let hiddenBelow = hidden;
      let groupBelow = groupedBy;
      if (isInactiveScreen(node, selectedTab) || isDevOverlay(node)) continue;
      const tabBelow = selectedTabOf(node) ?? selectedTab;
      if (node.tag !== HOST_COMPONENT && node.tag !== HOST_TEXT && !hidden) checkComposite(node);
      // A navigation header title, or the title of the selected tab (inactive tabs are skipped above):
      // VoiceOver and TalkBack read it when the screen opens.
      if (node.tag === HOST_COMPONENT && /HeaderConfig|TabsScreen/.test(String(node.type ?? ""))) {
        const p = node.memoizedProps ?? {};
        if (!p.hidden && typeof p.title === "string" && p.title.trim()) titled = true;
      }
      if (node.tag === HOST_COMPONENT && String(node.type ?? "") === "RCTVirtualText") {
        // A pressable span inside a paragraph (nested Text with onPress).
        const p = node.memoizedProps ?? {};
        const pressable = ["onPress", "onClick", "onResponderRelease", "onStartShouldSetResponder"].some((k) => typeof p[k] === "function");
        if ((pressable || roleOf(p) === "link") && !hidden) checkLinkLooks(node);
        // React Native gives such spans the link role by default. What screen readers expose as a
        // separate element: iOS, spans with the link or button role (RCTParagraphComponentAccessibilityProvider);
        // Android, link spans only (TextLayoutManager adds a clickable span for roleIsLink).
        const role = roleOf(p);
        const reachable = role === "link" || (platform === "ios" && role === "button");
        if (pressable && !hidden && !reachable) {
          let paragraph: AnyFiber | null = node.return as AnyFiber | null;
          while (paragraph && !(paragraph.tag === HOST_COMPONENT && isText(String(paragraph.type ?? "")))) paragraph = paragraph.return as AnyFiber | null;
          const box = paragraph ? hostBox(global, paragraph) : null;
          report(node, "inline-link", "error",
            `"${textContent(node).slice(0, 40)}" can be tapped inside a paragraph, but with accessibilityRole="${role ?? "none"}" ${platform === "android" ? "TalkBack" : "VoiceOver"} reads the paragraph as one element and cannot activate it. Use accessibilityRole="link" (React Native's default for pressable text), or make it a separate button.`, box);
        }
      }
      if (node.tag === HOST_COMPONENT) {
        const props = node.memoizedProps ?? {};
        const type = String(node.type ?? "");
        hiddenBelow = hidden || hidesSubtree(props);
        const box = hostBox(global, node);
        if (onScreen(box)) {
          checked++;
          const interactive = isInteractive(props, type);
          if (!interactive && !hiddenBelow && !groupedBy && !isText(type) && !/ScrollView|RecyclerView/.test(type) && box!.width * box!.height < 0.7 * rootArea) {
            const touch = ["onStartShouldSetResponder", "onResponderRelease", "onTouchEnd", "onClick", "onPress"].some((k) => typeof props[k] === "function");
            const drags = typeof props.onMoveShouldSetResponder === "function" || typeof props.onMoveShouldSetResponderCapture === "function";
            if (touch && !drags) {
              report(node, "touch-only", "error", "Responds to touch, but is not an accessible element: screen readers, switch control and keyboards cannot reach or activate it. Use a Pressable (or set accessible and accessibilityRole).", box);
            }
          }
          if (!hiddenBelow && typeof props.onTouchStart === "function" &&
            !["onTouchEnd", "onResponderRelease", "onPress", "onClick", "onMoveShouldSetResponder"].some((k) => typeof props[k] === "function")) {
            report(node, "pointer-down", "warning",
              "Acts on onTouchStart, when the finger goes down, and not when it is lifted: people who touch it by mistake cannot slide away to cancel. Act on release (onPress, or onTouchEnd), unless acting on touch down is essential.", box);
          }
          if (!hiddenBelow && (typeof props.onMoveShouldSetResponder === "function" || typeof props.onMoveShouldSetResponderCapture === "function") &&
            !(Array.isArray(props.accessibilityActions) && props.accessibilityActions.length > 0) && !/ScrollView/.test(type)) {
            report(node, "gesture-only", "warning", "Handles drag or swipe gestures (PanResponder) with no accessibilityActions: screen reader users cannot perform them. Offer the same actions as accessibilityActions or buttons.", box);
          }
          const style = flattenStyle(props.style);
          if (style.position === "absolute" && box!.width * box!.height >= 0.8 * rootArea && !hiddenBelow &&
            props.accessibilityViewIsModal !== true && props["aria-modal"] !== true && !/Modal/.test(type)) {
            const scrim = parseColor(style.backgroundColor);
            if (scrim && scrim[3] >= 0.2) overlays.push(node);
          }
          // A panel drawn over the screen (sheet, dialog, menu): checked below for where focus goes.
          if (style.position === "absolute" && box!.width * box!.height >= 0.15 * rootArea && !hiddenBelow) panels.push({ node, box: box! });
          // On Android, React Native turns focusable={false} (and tabIndex={-1}) into a view without its
          // click listener: a keyboard or D-pad may still focus it, but Enter or the centre key does
          // nothing (Pressable's onPress comes through that click). iOS ignores both props.
          if (platform === "android" && interactive && !hiddenBelow && (props.focusable === false || props.tabIndex === -1)) {
            report(node, "keyboard-unreachable", "error", `Works by touch only: ${props.tabIndex === -1 ? "tabIndex={-1}" : "focusable={false}"} removes the click that a keyboard's Enter, a D-pad's centre key and Switch Access send, so it cannot be activated without touch. Remove it.`, box);
          }
          if (interactive && hiddenBelow) {
            report(node, "hidden-interactive", "error", "Interactive element inside a part hidden from screen readers (accessibilityElementsHidden, aria-hidden or importantForAccessibility=\"no-hide-descendants\"): it can be tapped, but VoiceOver and TalkBack users cannot reach it.", box);
          } else if (interactive && groupedBy && !hiddenBelow) {
            report(node, "nested-interactive", "error", `Interactive element inside another accessible element (${displayName(groupedBy)}): the screen reader reads them as one stop, so this one cannot be focused or activated on its own.`, box);
          }
          if (!hiddenBelow && !groupedBy && isFocusable(props, type, platform)) {
            const text = isText(type);
            if (!text || textContent(node)) {
              addStop(node, props, type, box, interactive);
              stopFibers.push(node);
              const role = roleOf(props);
              if (role === "header" || role === "heading") titled = true;
              const change = text ? changedTexts.get(idOf(node as any)) : undefined;
              if (change && !interactive && !inLiveRegion(node) && Date.now() - change.at < 10 * 60_000) {
                report(node, "status-not-announced", "info",
                  `Changed from "${change.from.slice(0, 30)}" to "${change.to.slice(0, 30)}" without being announced. If it reports the result of an action (a count, "Saved", an error), put it in a live region (accessibilityLiveRegion="polite") or announce it (AccessibilityInfo.announceForAccessibility).`, box);
              }
              checkStop(node, props, type, box, interactive);
              if (text && !interactive && !roleOf(props) && headingLike(flattenStyle(props.style))) {
                report(node, "heading-not-marked", "warning", `"${textContent(node).slice(0, 40)}" looks like a heading but is not announced as one: add accessibilityRole="header" so screen reader users can jump between headings.`, box);
              }
            }
            if (props.accessible === true || text || TEXT_INPUT.test(type)) groupBelow = node;
          }
          if (/Image/.test(type) && !interactive && !label(props) && !hiddenBelow && !groupedBy && !notOwnElement(props)) {
            report(node, "image-label", "warning", "Image has no text alternative (accessibilityLabel). Label it, or mark it decorative with accessible={false}.", box);
          }
          if (/Image/.test(type)) inventory.images++;
          if (TEXT_INPUT.test(type)) inventory.inputs++;
          if (interactive) inventory.interactive++;
          if (isText(type) && !hiddenBelow) {
            inventory.texts++;
            const content = textContent(node, 200);
            if (content) texts.push({ node, box: box!, content, color: parseColor(flattenStyle(props.style).color), live: inLiveRegion(node) });
          }
          checkVisual(node, props, type, box!, interactive);
        }
      }
      visit(node.child as AnyFiber | null, hiddenBelow, groupBelow, tabBelow);
    }
  }

  for (const r of fiberRoots(global)) visit(r.current?.child ?? null, false, null);

  // Forms: the field's purpose, and how errors are shown and announced.
  for (const field of fields) {
    const { node, props, box } = field;
    if (props.editable === false) continue;
    const purpose = inputPurpose(props);
    const declared = platform === "ios" ? props.textContentType : props.autoComplete;
    if (purpose && (declared == null || declared === "" || declared === "none" || declared === "off")) {
      report(node, "input-purpose", "warning",
        `This ${purpose.replace(/-/g, " ")} field does not declare its purpose, so autofill and assistive technologies cannot recognise it. Set autoComplete="${purpose}" (React Native passes it to Android, and as textContentType to iOS).`, box);
    }
    // Error text next to the field: just below it (or just above), overlapping horizontally.
    const near = texts.filter((t) => {
      const below = t.box.y >= box.y + box.height - 4 && t.box.y - (box.y + box.height) <= 60;
      const above = t.box.y + t.box.height <= box.y + 4 && box.y - (t.box.y + t.box.height) <= 8;
      const across = Math.min(t.box.x + t.box.width, box.x + box.width) - Math.max(t.box.x, box.x) > 0;
      return (below || above) && across;
    });
    const errors = near.filter((t) => isErrorColor(t.color) || (ERROR_WORDS.test(t.content) && t.box.y > box.y));
    const style = flattenStyle(props.style);
    const edge = parseColor(style.borderColor ?? style.borderBottomColor);
    const edgeWidth = style.borderWidth ?? style.borderBottomWidth ?? 0;
    if (errors.length === 0 && edgeWidth > 0 && isErrorColor(edge)) {
      report(node, "error-colour-only", "error",
        "The field's red border is the only sign of an error: people who cannot tell red apart, and screen reader users, are not told. Show the error as text next to the field and include it in the field's accessibilityHint (or announce it).", box);
    }
    const spoken = [label(props), props.accessibilityHint, props["aria-describedby"], props.accessibilityLabelledBy].filter((w) => typeof w === "string").join(" ").toLowerCase();
    for (const error of errors) {
      if (error.live || spoken.includes(error.content.toLowerCase().slice(0, 20))) continue;
      report(error.node, "error-not-announced", "warning",
        `"${error.content.slice(0, 50)}" describes an error in the field next to it, but screen readers do not tell the user: it is not in the field's label or hint, nor in a live region. Add it to the field's accessibilityHint, or show it in a live region (accessibilityLiveRegion="polite" / accessibilityRole="alert").`, error.box);
    }
  }

  // Overlays that are not modal: what is behind them is still read.
  for (const overlay of overlays) {
    const inside = new Set<AnyFiber>();
    const stack: AnyFiber[] = overlay.child ? [overlay.child as AnyFiber] : [];
    while (stack.length > 0) {
      const f = stack.pop()!;
      inside.add(f);
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (f.child) stack.push(f.child as AnyFiber);
    }
    const behind = stopFibers.filter((f) => !inside.has(f) && f !== overlay).length;
    if (behind > 0) {
      report(overlay, "overlay-not-modal", "warning",
        `Covers the screen but is not modal: VoiceOver and TalkBack still read the ${behind} element${behind > 1 ? "s" : ""} behind it. Set accessibilityViewIsModal (iOS) / aria-modal, hide the content behind (importantForAccessibility="no-hide-descendants"), or use Modal.`, hostBox(global, overlay));
    }
  }
  // Panels that opened after what they are drawn in (their parent view was there first) without the
  // app moving focus into them: VoiceOver and
  // TalkBack stay on what was focused before (now behind the panel), and users do not learn that it
  // opened. A native Modal moves focus by itself.
  const within = (f: AnyFiber, ancestor: AnyFiber) => {
    for (let p = f.return as AnyFiber | null; p; p = p.return as AnyFiber | null) if (p === ancestor || p === (ancestor as any).alternate) return true;
    return false;
  };
  /** The host view the panel is drawn in (null inside a native Modal, which moves focus itself). */
  const containerOf = (f: AnyFiber): AnyFiber | null => {
    let parent: AnyFiber | null = null;
    for (let p = f.return as AnyFiber | null; p; p = p.return as AnyFiber | null) {
      if (p.tag !== HOST_COMPONENT) continue;
      if (/ModalHostView/.test(String(p.type ?? ""))) return null;
      parent ??= p;
    }
    return parent;
  };
  const panelNotes: string[] = [];
  for (const panel of panels) {
    const note = (why: string) => panelNotes.push(`${displayName(panel.node)}@${Math.round(panel.box.y)}: ${why}`);
    if (panels.some((other) => other !== panel && within(panel.node, other.node))) {
      note("inside another panel");
      continue;
    }
    const opened = firstSeen.get(idOf(panel.node as any));
    const container = containerOf(panel.node);
    if (opened === undefined || !container) {
      note(opened === undefined ? "not seen opening" : "in a Modal");
      continue;
    }
    const screenOpened = firstSeen.get(idOf(container as any)) ?? opened;
    if (opened - screenOpened < 500) {
      note(`appeared with what it is drawn in (${opened - screenOpened} ms)`);
      continue;
    }
    const controls = stopFibers.filter((f) => within(f, panel.node) && isInteractive(f.memoizedProps ?? {}, String(f.type ?? "")));
    if (controls.length === 0) {
      note("no controls");
      continue;
    }
    if (focusMoves.some((m) => m.at >= opened - 200)) {
      note("focus moved");
      continue;
    }
    note("reported");
    report(panel.node, "focus-not-moved", "warning",
      `Opened over the screen ${Math.round((Date.now() - opened) / 1000)} s ago, but the app did not move screen reader focus into it: VoiceOver and TalkBack stay on what was focused before, and users are not told it opened. Move focus to its title or first control (AccessibilityInfo.sendAccessibilityEvent(ref, "focus")), or present it with Modal.`, panel.box);
  }
  lastPanelNotes = panelNotes;
  // Messages that went away on their own within five seconds (seen since the runtime started).
  for (const m of quickMessages) {
    // Only on the screen it was shown on: the view it was drawn in is still there.
    if (Date.now() - m.removed > 10 * 60_000 || m.parent === null || !fiberOf(global, m.parent)) continue;
    issues.push({
      rule: "message-too-fast", severity: "warning", id: m.id, owners: m.owners, element: m.element, frame: null, site: m.site,
      message: `"${m.text.slice(0, 50)}" was shown for ${((m.removed - m.appeared) / 1000).toFixed(1)} s and then removed. If it went away on its own, people who read slowly or use a screen reader or magnifier can miss it: keep it until it is dismissed, or let people turn the time limit off or extend it.`,
    });
  }
  // A screen without a title: nothing tells screen reader users where they are when it opens.
  // Reported for the whole screen by auditVisible, not mixed with the elements' issues.
  let untitled: A11yIssue | null = null;
  if (!titled && stopFibers.length > 0) {
    report(stopFibers[0], "screen-title", "warning",
      "This screen has no title: no navigation header title and no heading. When it opens, screen reader users do not hear where they are. Show a header title, or mark the screen's main title with accessibilityRole=\"header\".", null);
    untitled = issues.pop() ?? null;
  }
  // Sound that plays by itself, with no control on screen to pause or mute it (WCAG 1.4.2).
  const audioControls = focus.filter((s) => s.interactive && /pause|stop|mute|sound|volume|arr[êe]ter|muet|son\b/i.test(`${s.label} ${s.hint ?? ""}`));
  for (const s of sounding) {
    if (s.controls || audioControls.length > 0) continue;
    report(s.host, "audio-autoplay", s.known ? "error" : "warning",
      `${s.known ? "Plays sound" : "Plays, unmuted,"} by itself for more than 3 seconds with no control to pause, stop or mute it: it covers what VoiceOver and TalkBack say. Start it muted or paused, or show a pause / mute button (or nativeControls).`, s.box);
  }
  inventory.videos = checkedVideos.size;
  return { issues, focus, root: root ? { width: root.width, height: root.height } : null, checked, platform, untitled, inventory, pixelChecks };
}

/** Defects of the reading order and of neighbouring announcements, on the visible stops. */
export function sequenceIssues(focus: FocusStop[]): A11yIssue[] {
  const issues: A11yIssue[] = [];
  const issue = (stop: FocusStop, rule: A11yIssue["rule"], severity: Severity, message: string): A11yIssue => ({
    rule, severity, message, id: stop.id, owners: stop.owners, element: stop.element, frame: stop.frame, site: stop.site,
  });
  for (let i = 1; i < focus.length; i++) {
    const prev = focus[i - 1];
    const stop = focus[i];
    const a = prev.frame;
    const b = stop.frame;
    // Read after an element that is entirely below it, in the same column.
    if (a && b && b.y + b.height <= a.y && b.x < a.x + a.width && a.x < b.x + b.width) {
      issues.push(issue(stop, "reading-order", "info", `Read after "${prev.label || prev.element}" although it is shown above it: the screen reader order does not follow the visual order.`));
    }
    if (stop.label && prev.label && stop.label.trim().toLowerCase() === prev.label.trim().toLowerCase()) {
      issues.push(issue(stop, "duplicate-announcement", "info", `"${stop.label}" is announced twice in a row (by ${prev.element} and ${stop.element}): group them or hide one from screen readers.`));
    }
  }
  return issues;
}

// ---- Visibility ----

/** Whether `fiber` is `target` or inside it (`return` links, either copy of a fiber). */
function isWithin(fiber: AnyFiber | null, target: AnyFiber): boolean {
  const alternate = (target as any).alternate;
  for (let node = fiber, steps = 0; node && steps < 1000; node = node.return as AnyFiber | null, steps++) {
    if (node === target || (alternate && node === alternate)) return true;
  }
  return false;
}

/**
 * Whether a screen container shows something other than the current screen: an inactive tab
 * (react-native-screens tabs: its screenKey differs from the host's selected key) or an inactive
 * stack screen (activityState 0). Its content stays mounted, with frames on screen.
 */
export function isInactiveScreen(fiber: AnyFiber, selectedTab: string | null): boolean {
  if (fiber.tag !== HOST_COMPONENT) return false;
  const type = String(fiber.type ?? "");
  const props = fiber.memoizedProps ?? {};
  if (/TabsScreen/.test(type) && selectedTab != null && typeof props.screenKey === "string") return props.screenKey !== selectedTab;
  if (/^RNSScreen$|ScreenView$/.test(type) && props.activityState === 0) return true;
  return false;
}

/** React Native's development overlays (LogBox): not part of the app. */
export function isDevOverlay(fiber: AnyFiber): boolean {
  return fiber.tag !== HOST_COMPONENT && fiber.tag !== 6 && /^LogBox/.test(displayName(fiber));
}

/** The selected tab of a react-native-screens tab host, if this fiber is one. */
export function selectedTabOf(fiber: AnyFiber): string | null {
  if (fiber.tag !== HOST_COMPONENT || !/TabsHost/.test(String(fiber.type ?? ""))) return null;
  const props = fiber.memoizedProps ?? {};
  const key = props.navStateRequest?.selectedScreenKey ?? props.selectedScreenKey;
  return typeof key === "string" ? key : null;
}

/** Screen containers (react-native-screens, tab screens): what is under one is a separate screen. */
const SCREEN_HOST = /Screen|TabsHost|Tabs?Screen/;

/**
 * Whether `container` holds `target` on the same screen: views that are not touch targets
 * themselves (images, text) answer a hit test with their container.
 */
function isSameScreenContainer(container: AnyFiber, target: AnyFiber): boolean {
  const alternate = (container as any).alternate;
  for (let node = target.return as AnyFiber | null, steps = 0; node && steps < 1000; node = node.return as AnyFiber | null, steps++) {
    if (node === container || (alternate && node === alternate)) return true;
    if (node.tag === HOST_COMPONENT && SCREEN_HOST.test(String(node.type ?? ""))) return false;
  }
  return false;
}

/**
 * Audits what is actually on screen: issues and focus stops are kept only when a touch at the
 * element's center lands on it (or inside it, or on its container on the same screen). Inactive
 * tabs, screens under a modal and covered views are mounted with frames on screen, but not shown.
 */
/**
 * Whether elements are actually shown: a touch at an element's center must land on it, inside it,
 * or on its container on the same screen. Inactive tabs, screens under a modal and covered views
 * are mounted with frames on screen, but not shown.
 */
export function visibilityChecker(global: any): (id: number, frame: Box | null) => Promise<boolean> {
  const root = rootHostInstance(global);
  const fibersById = new Map<number, AnyFiber>();
  for (const r of fiberRoots(global)) {
    const stack: AnyFiber[] = r.current ? [r.current] : [];
    while (stack.length > 0) {
      const f = stack.pop()!;
      if (f.tag === HOST_COMPONENT) fibersById.set(idOf(f as any), f);
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (f.child) stack.push(f.child as AnyFiber);
    }
  }
  const visible = new Map<number, boolean>();
  return async (id, frame) => {
    const known = visible.get(id);
    if (known !== undefined) return known;
    let result = true;
    const fiber = fibersById.get(id);
    if (root && fiber && frame) {
      try {
        const data = await viewDataAt(global, root, frame.x + frame.width / 2, frame.y + frame.height / 2);
        const hit = (data?.closestInstance ?? null) as AnyFiber | null;
        if (hit) result = isWithin(hit, fiber) || isSameScreenContainer(hit, fiber);
      } catch {
        result = true;
      }
    }
    visible.set(id, result);
    return result;
  };
}

/** The audit of what is actually on screen (see visibilityChecker). */
export async function auditVisible(global: any, options: AuditOptions): Promise<AuditResult> {
  const result = audit(global, options);
  const shown = visibilityChecker(global);
  const focus: FocusStop[] = [];
  for (const stop of result.focus) if (await shown(stop.id, stop.frame)) focus.push({ ...stop, order: focus.length + 1 });
  const issues: A11yIssue[] = [];
  for (const issue of result.issues) if (await shown(issue.id, issue.frame)) issues.push(issue);
  const pixelChecks: PixelCheck[] = [];
  for (const check of result.pixelChecks ?? []) if (await shown(check.id, check.frame)) pixelChecks.push(check);
  const { untitled, ...rest } = result;
  return { ...rest, focus, pixelChecks, issues: [...issues, ...sequenceIssues(focus), ...(untitled ? [untitled] : [])] };
}

export function installA11y(runtime: Runtime, global: any) {
  // Text changes are followed from the start, so status messages shown before an audit count.
  try {
    watchTextChanges(global);
  } catch {
    // no React yet: started on the first audit
  }
  runtime.register("a11yAudit", (args: { minTarget?: number; platform?: Platform }) => {
    watchTextChanges(global);
    return auditVisible(global, { minTarget: args?.minTarget ?? 44, platform: args?.platform === "android" ? "android" : "ios" });
  });
}
