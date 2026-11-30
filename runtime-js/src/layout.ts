import { type A11yIssue, flattenStyle, isDevOverlay, isInactiveScreen, ownership, selectedTabOf, type Severity, textContent, visibilityChecker } from "./a11y";
import type { Runtime } from "./bridge";
import { type Box, displayName, type Fiber, fiberRoots, HOST_COMPONENT, hostBox } from "./fiber";
import { rootHostInstance } from "./inspector";
import { idOf } from "./tree";

type AnyFiber = Fiber & { tag: number; memoizedProps?: any };

/** A text view's layout, compared before and after a setting changes. */
export interface TextLayout {
  id: number;
  frame: Box;
  text: string;
  /** Follows the system text size (allowFontScaling is not false). */
  scalable: boolean;
  /** numberOfLines, when the text is limited to a number of lines. */
  lines: number | null;
  /** The frame of the closest container that clips its content (overflow: hidden). */
  clip: Box | null;
  /** Inside a horizontally scrolling view: running past the screen edge is expected. */
  scrollsHorizontally: boolean;
  /** An image (icon) rather than text: its key is what it shows, to match it after a restart. */
  image?: boolean;
  /** Flipped horizontally (transform scaleX: -1 on it or a container): a mirrored icon. */
  flipped?: boolean;
  /** The text's font size and line height (style; null when not set). */
  fontSize?: number | null;
  lineHeight?: number | null;
  /** The frame of the view it is laid out in. */
  parent?: Box | null;
  /** How many characters it shows. */
  length?: number;
}

export interface LayoutSnapshot {
  root: { width: number; height: number } | null;
  texts: TextLayout[];
  /** Whether the layout was right-to-left. */
  rtl?: boolean;
  /** The JavaScript session: after a restart, view ids start again and mean other views. */
  session?: string;
}

/** Arrows that keep pointing the same way in right-to-left text (not Unicode bidi-mirrored). */
const ARROWS = /^[\s\u2190\u2192\u21E6\u21E8\u2794\u279C\u27A1\u2B05\u25B6\u25C0\u25BA\u25C4\u25B8\u25C2\u2B95]+$/u;
/** Image names of directional icons. */
const DIRECTIONAL = /(chevron|arrow|caret|back|forward|next|previous)[-_.]?(left|right|forward|back)?/i;

/** The frame of the closest host view a fiber is laid out in. */
function hostParentBox(global: any, fiber: AnyFiber): Box | null {
  for (let p = fiber.return as AnyFiber | null; p; p = p.return as AnyFiber | null) {
    if (p.tag === HOST_COMPONENT) return hostBox(global, p);
  }
  return null;
}

function isFlipped(style: any): boolean {
  const transform = flattenStyle(style).transform;
  return Array.isArray(transform) && transform.some((t: any) => t && (t.scaleX === -1 || t.rotateY === "180deg"));
}

function imageKey(props: any): string | null {
  const source = props?.source;
  const uri = typeof source === "object" && source ? (Array.isArray(source) ? source[0]?.uri : source.uri) : null;
  if (typeof uri === "string") return uri.split("?")[0].split("/").pop() ?? null;
  if (typeof source === "number") return `asset:${source}`;
  return null;
}

function isText(type: string) {
  return /Text$/.test(type) && type !== "RCTVirtualText";
}

/** Where every visible text is, and what may clip it. */
export async function layoutSnapshot(global: any): Promise<LayoutSnapshot> {
  let root: { width: number; height: number } | null = null;
  try {
    const r = rootHostInstance(global)?.getBoundingClientRect?.();
    if (r) root = { width: r.width, height: r.height };
  } catch {
    root = null;
  }
  const texts: TextLayout[] = [];
  // On the screen's rows; sideways, also what was pushed past an edge (to find it there).
  const onScreen = (b: Box) => !root || (b.x < 2 * root.width && b.x + b.width > -root.width && b.y + b.height / 2 >= 0 && b.y + b.height / 2 <= root.height);
  function visit(fiber: AnyFiber | null, clip: Box | null, horizontal: boolean, selectedTab: string | null = null, flipped = false) {
    for (let node = fiber; node && texts.length < 500; node = node.sibling as AnyFiber | null) {
      let clipBelow = clip;
      let horizontalBelow = horizontal;
      let flippedBelow = flipped;
      if (isInactiveScreen(node, selectedTab) || isDevOverlay(node)) continue;
      const tabBelow = selectedTabOf(node) ?? selectedTab;
      if (node.tag === HOST_COMPONENT) {
        const props = node.memoizedProps ?? {};
        const type = String(node.type ?? "");
        if (/HorizontalScrollView/.test(type) || (/ScrollView/.test(type) && props.horizontal === true)) horizontalBelow = true;
        if (isFlipped(props.style)) flippedBelow = true;
        if (/Image/.test(type)) {
          const key = imageKey(props);
          const frame = hostBox(global, node);
          if (key && frame && frame.width > 0 && frame.height > 0 && frame.width < 200 && onScreen(frame)) {
            texts.push({ id: idOf(node as any), frame, text: `image:${key}`, scalable: false, lines: null, clip, scrollsHorizontally: horizontal, image: true, flipped: flippedBelow });
          }
        }
        if (isText(type)) {
          const frame = hostBox(global, node);
          const content = textContent(node);
          // Text scrolled out of view is not shown: not part of this screen's layout check.
          if (frame && frame.width > 0 && frame.height > 0 && content && onScreen(frame)) {
            texts.push({
              id: idOf(node as any),
              frame,
              text: content.slice(0, 60),
              scalable: props.allowFontScaling !== false,
              lines: typeof props.numberOfLines === "number" && props.numberOfLines > 0 ? props.numberOfLines : null,
              clip,
              scrollsHorizontally: horizontal,
              flipped: flippedBelow,
              fontSize: typeof flattenStyle(props.style).fontSize === "number" ? flattenStyle(props.style).fontSize : null,
              parent: hostParentBox(global, node),
              length: content.length,
              lineHeight: typeof flattenStyle(props.style).lineHeight === "number" ? flattenStyle(props.style).lineHeight : null,
            });
          }
          // Nested (virtual) text belongs to this text: not visited separately.
          continue;
        }
        // A scroll view does not cut its content off: it scrolls. Clipping is what fixed containers do.
        if (/ScrollView/.test(type)) clipBelow = null;
        else if (flattenStyle(props.style).overflow === "hidden") {
          const box = hostBox(global, node);
          if (box && box.width > 0 && box.height > 0) clipBelow = box;
        }
      }
      visit(node.child as AnyFiber | null, clipBelow, horizontalBelow, tabBelow, flippedBelow);
    }
  }
  for (const r of fiberRoots(global)) visit(r.current?.child ?? null, null, false);
  const shown = visibilityChecker(global);
  const visible: TextLayout[] = [];
  for (const text of texts) if (await shown(text.id, text.frame)) visible.push(text);
  global.__DOCKSIDE_SESSION__ ??= `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return { root, texts: visible, rtl: isRTL(global), session: global.__DOCKSIDE_SESSION__ };
}

/** Whether React Native lays out right to left now. */
function isRTL(global: any): boolean | undefined {
  try {
    const metro = global.__r;
    const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
    let rtl: boolean | undefined;
    modules?.forEach((m: any) => {
      if (rtl !== undefined || !/Libraries\/ReactNative\/I18nManager\.js$/.test(m?.verboseName ?? "") || !m.isInitialized) return;
      const i18n = m.publicModule?.exports?.default ?? m.publicModule?.exports;
      rtl = typeof i18n?.getConstants === "function" ? !!i18n.getConstants().isRTL : i18n?.isRTL;
    });
    return rtl;
  } catch {
    return undefined;
  }
}

const area = (b: Box) => Math.max(0, b.width) * Math.max(0, b.height);

function intersection(a: Box, b: Box): number {
  const w = Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x);
  const h = Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y);
  return w > 0 && h > 0 ? w * h : 0;
}

function overlaps(a: Box, b: Box): boolean {
  return intersection(a, b) > 0.25 * Math.min(area(a), area(b));
}

/** How far a frame runs past its clipping container, in points (0 when it fits). */
function overflowBeyond(frame: Box, clip: Box | null): number {
  if (!clip) return 0;
  return Math.max(0, clip.x - frame.x, clip.y - frame.y, frame.x + frame.width - (clip.x + clip.width), frame.y + frame.height - (clip.y + clip.height));
}

function offScreen(text: TextLayout, root: { width: number; height: number } | null): boolean {
  if (!root || text.scrollsHorizontally) return false;
  return text.frame.x < -1 || text.frame.x + text.frame.width > root.width + 1;
}

export interface CompareOptions {
  /** What changed, e.g. "At the largest text size" or "In landscape". */
  context: string;
  /** Whether text is expected to grow (text size change). */
  textSizeIncreased: boolean;
  /** Whether the layout was switched to right-to-left: elements are expected to be mirrored. */
  mirrored?: boolean;
  /** Whether the WCAG text spacing was applied: text boxes are expected to grow with their lines. */
  spacing?: boolean;
  /** Whether texts were made longer (pseudo-localization): their views are expected to grow too. */
  longerText?: boolean;
}

/**
 * Problems a setting change introduced: text that did not grow, and text newly clipped, cut to its
 * line limit, overlapping other text or running off screen.
 */
export function compareLayouts(global: any, before: LayoutSnapshot, after: LayoutSnapshot, options: CompareOptions): A11yIssue[] {
  const issues: A11yIssue[] = [];
  // Ids of another JavaScript session (the app restarted) name other views: match by content only.
  const sameSession = !before.session || !after.session || before.session === after.session;
  const byId = new Map(sameSession ? before.texts.map((t) => [t.id, t]) : []);
  // A recreated screen (Android recreates the activity when the font scale changes) has new ids:
  // its texts are matched by content.
  const byText = new Map<string, TextLayout>();
  for (const t of before.texts) if (!byText.has(t.text)) byText.set(t.text, t);
  const previous = { get: (id: number) => byId.get(id) ?? byText.get(after.texts.find((t) => t.id === id)?.text ?? "\u0000"), has: (id: number) => previous.get(id) !== undefined };
  const fibers = new Map<number, AnyFiber>();
  for (const r of fiberRoots(global)) {
    const stack: AnyFiber[] = r.current ? [r.current] : [];
    while (stack.length > 0) {
      const f = stack.pop()!;
      if (f.tag === HOST_COMPONENT) fibers.set(idOf(f as any), f);
      if (f.sibling) stack.push(f.sibling as AnyFiber);
      if (f.child) stack.push(f.child as AnyFiber);
    }
  }
  function report(text: TextLayout, rule: A11yIssue["rule"], severity: Severity, message: string) {
    const fiber = fibers.get(text.id);
    const { owners, site } = fiber ? ownership(fiber) : { owners: [], site: {} };
    issues.push({
      rule, severity, message: `${options.context}: ${message}`, id: text.id, owners,
      element: fiber ? displayName(fiber) : "Text", frame: text.frame, site,
    });
  }

  if (options.textSizeIncreased) {
    // How much text grew overall, to tell an app that ignores the setting from single texts.
    const growth = after.texts
      .filter((t) => t.scalable && !t.image && previous.has(t.id))
      .map((t) => t.frame.height / Math.max(1, previous.get(t.id)!.frame.height))
      .sort((a, b) => a - b);
    const median = growth.length > 0 ? growth[Math.floor(growth.length / 2)] : 1;
    if (median < 1.1 && growth.length > 0) {
      const first = after.texts.find((t) => t.scalable && previous.has(t.id))!;
      report(first, "text-not-scaling", "error", "text on this screen did not grow at all: the app ignores the system text size.");
    } else {
      for (const text of after.texts) {
        const old = previous.get(text.id);
        if (!old || !text.scalable || text.image) continue;
        const grew = text.frame.height / Math.max(1, old.frame.height);
        if (text.lines !== null && grew < 1.1 && median >= 1.3) {
          report(text, "text-truncated", "error", `"${text.text}" is limited to ${text.lines} line${text.lines > 1 ? "s" : ""} (numberOfLines) and is cut off instead of growing.`);
        } else if (grew < 1.1 && median >= 1.3) {
          report(text, "text-not-scaling", "error", `"${text.text}" did not grow with the system text size (others grew ${Math.round((median - 1) * 100)}%).`);
        }
      }
    }
  }

  // Text that needs more room than the view it is in gives it (a fixed size): cut off.
  const room = options.spacing ? { line: 1.5, letters: 0.12, label: "with the larger spacing" } : options.longerText ? { line: 1.25, letters: 0, label: "with longer text" } : null;
  if (room) {
    for (const text of after.texts) {
      if (text.image || text.lines !== null || !text.parent || !text.length) continue;
      const size = text.fontSize ?? 14;
      const charWidth = 0.55 * size + room.letters * size;
      const width = Math.max(1, text.frame.width);
      const longestWord = Math.max(...text.text.split(/\s+/).map((w) => w.length));
      const heldWide = Math.abs(text.frame.x + text.frame.width - (text.parent.x + text.parent.width)) <= 1.5;
      if (heldWide && longestWord * charWidth > width * 1.1) {
        report(text, "text-clipped", "error",
          `"${text.text}" is cut off: its longest word needs about ${Math.round(longestWord * charWidth)} pt and the view it is in gives it ${Math.round(width)} pt. Let that view grow with the text (no fixed width), or let the text shrink or wrap.`);
        continue;
      }
      const lines = Math.max(1, Math.ceil((text.length * charWidth) / width));
      const needed = lines * Math.max(text.lineHeight ?? 0, room.line * size);
      const held = Math.abs(text.frame.y + text.frame.height - (text.parent.y + text.parent.height)) <= 1.5;
      if (held && text.frame.height < needed * 0.95) {
        report(text, "text-clipped", "error",
          `"${text.text}" is cut off ${room.label}: its ${lines} line${lines > 1 ? "s" : ""} need about ${Math.round(needed)} pt, but the view it is in holds it to ${Math.round(text.frame.height)} pt. Let that view grow with the text (no fixed height; minHeight instead).`);
      }
    }
  }

  if (options.mirrored && before.root && after.root) {
    const width = after.root.width;
    const tolerance = Math.max(6, 0.03 * width);
    let mirroredCount = 0;
    const stayed: TextLayout[] = [];
    // Matched by content after a restart: a text shown twice cannot tell which was which.
    const counts = new Map<string, number>();
    for (const t of before.texts) counts.set(t.text, (counts.get(t.text) ?? 0) + 1);
    for (const item of after.texts) {
      const old = previous.get(item.id);
      if (!old || (!sameSession && (counts.get(item.text) ?? 0) > 1)) continue;
      const expected = width - old.frame.x - old.frame.width;
      const centred = Math.abs(old.frame.x + old.frame.width / 2 - width / 2) < tolerance;
      if (centred || old.frame.width > 0.9 * width) continue;
      if (Math.abs(item.frame.x - expected) <= tolerance) mirroredCount++;
      else stayed.push(item);
      (item as any).expectedX = expected;
      (item as any).oldX = old.frame.x;
    }
    // Only when the screen as a whole did turn right-to-left (most moved to the mirrored place).
    if (mirroredCount > 0 && mirroredCount >= stayed.length) {
      for (const item of stayed.slice(0, 20)) {
        const what = item.image ? "this image" : `"${item.text}"`;
        const fix = "Position it with start/end (marginStart, paddingEnd, start) rather than a fixed left/right or translateX, and avoid direction: 'ltr'.";
        if (Math.abs(item.frame.x - (item as any).oldX) <= tolerance) {
          const side = item.frame.x + item.frame.width / 2 < width / 2 ? "left" : "right";
          report(item, "rtl-not-mirrored", "warning", `${what} stays on the ${side}, where it was in left-to-right layout: it is not mirrored, so it reads in the wrong order. ${fix}`);
        } else {
          const off = item.frame.x + item.frame.width > width + 1 || item.frame.x < -1 ? ", partly off the screen" : "";
          report(item, "rtl-not-mirrored", "warning", `${what} is ${Math.round(Math.abs(item.frame.x - (item as any).expectedX))} pt from where the mirrored layout puts it${off}. ${fix}`);
        }
      }
    }
    for (const item of after.texts) {
      const directional = item.image ? DIRECTIONAL.test(item.text) : ARROWS.test(item.text);
      if (directional && !item.flipped) {
        report(item, "rtl-icon", "warning",
          `${item.image ? `the icon ${item.text.replace(/^image:/, "")}` : `the arrow "${item.text.trim()}"`} still points the left-to-right way. In right-to-left layout, flip directional icons (transform: [{ scaleX: I18nManager.isRTL ? -1 : 1 }]) or use the opposite arrow.`);
      }
    }
  }

  for (const text of after.texts) {
    const old = previous.get(text.id);
    if (text.image) continue;
    const overflow = overflowBeyond(text.frame, text.clip);
    if (overflow > 2 && (!old || overflowBeyond(old.frame, old.clip) <= 2)) {
      report(text, "text-clipped", "error", `"${text.text}" runs ${Math.round(overflow)} pt past a container that hides overflow, so part of it is cut off.`);
    }
    if (offScreen(text, after.root) && (!old || !offScreen(old, before.root))) {
      report(text, "content-offscreen", "error", `"${text.text}" runs past the edge of the screen.`);
    }
  }
  const words = after.texts.filter((t) => !t.image);
  for (let i = 0; i < words.length; i++) {
    for (let j = i + 1; j < words.length; j++) {
      const a = words[i];
      const b = words[j];
      if (!overlaps(a.frame, b.frame)) continue;
      const oldA = previous.get(a.id);
      const oldB = previous.get(b.id);
      if (oldA && oldB && overlaps(oldA.frame, oldB.frame)) continue;
      report(b, "text-overlap", "error", `"${b.text}" overlaps "${a.text}".`);
    }
  }
  return issues.slice(0, 200);
}

export function installLayout(runtime: Runtime, global: any) {
  runtime.register("layoutSnapshot", () => layoutSnapshot(global));
  runtime.register("layoutCompare", async (args: { before: LayoutSnapshot; context: string; textSizeIncreased?: boolean; mirrored?: boolean; spacing?: boolean; longerText?: boolean }) => {
    const after = await layoutSnapshot(global);
    const mirrored = !!args.mirrored && after.rtl === true && args.before.rtl !== true;
    return {
      issues: compareLayouts(global, args.before, after, { context: args.context, textSizeIncreased: !!args.textSizeIncreased, mirrored, spacing: !!args.spacing, longerText: !!args.longerText }),
      root: after.root,
      rtl: after.rtl ?? null,
    };
  });
}
