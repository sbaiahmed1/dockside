import { describe, expect, it } from "vitest";
import { audit, auditVisible, contrastRatio, flattenStyle, inputPurpose, isErrorColor, labelContainsText, markSeen, parseColor, recordFocusMove, recordTexts, resetRecords, sequenceIssues } from "../src/a11y";
import { idOf } from "../src/tree";

function node(partial: any) {
  return { tag: 5, type: "RCTView", stateNode: null, return: null, child: null, sibling: null, memoizedProps: {}, ...partial };
}

function link(parent: any, children: any[]) {
  parent.child = children[0] ?? null;
  children.forEach((child, i) => {
    child.return = parent;
    child.sibling = children[i + 1] ?? null;
  });
  return parent;
}

const text = (value: string) => node({ tag: 6, type: null, memoizedProps: value });

/** A screen whose host views report the given frames through Fabric. */
function screen(children: any[], frames: Map<any, number[]>) {
  const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: 400, height: 800 }) };
  const rootHost = node({ type: "RCTView", stateNode: rootView, memoizedProps: { style: { backgroundColor: "#ffffff" } } });
  const component = node({ tag: 0, type: function Screen() {}, memoizedProps: {} });
  const rootFiber = node({ tag: 3 });
  link(rootFiber, [rootHost]);
  link(rootHost, [component]);
  link(component, children);
  children.forEach((c) => (c._debugOwner = component));
  for (const [fiber] of frames) fiber.stateNode = { node: fiber, canonical: { publicInstance: null } };
  return {
    __REACT_DEVTOOLS_GLOBAL_HOOK__: { renderers: new Map([[1, {}]]), getFiberRoots: () => new Set([{ current: rootFiber }]) },
    nativeFabricUIManager: { getBoundingClientRect: (n: any) => frames.get(n) ?? null },
  };
}

const press = (props: any = {}) => ({ accessible: true, onResponderRelease: () => {}, ...props });

describe("accessibility audit", () => {
  it("parses colors and computes WCAG contrast", () => {
    expect(parseColor("#fff")).toEqual([255, 255, 255, 1]);
    expect(parseColor("rgba(0, 0, 0, 0.5)")).toEqual([0, 0, 0, 0.5]);
    expect(parseColor(0xff336699)).toEqual([0x33, 0x66, 0x99, 1]);
    expect(parseColor({ semantic: ["label"] })).toBeNull();
    expect(contrastRatio([0, 0, 0, 1], [255, 255, 255, 1])).toBeCloseTo(21, 0);
    expect(flattenStyle([{ color: "red" }, [{ fontSize: 12 }, null]])).toEqual({ color: "red", fontSize: 12 });
  });

  it("reports unlabeled, role-less and small interactive elements", () => {
    const iconButton = node({ memoizedProps: press() });
    const labelled = node({ memoizedProps: press({ accessibilityRole: "button" }) });
    link(labelled, [node({ type: "RCTText", memoizedProps: {} })]);
    link(labelled.child, [text("Save")]);
    const roomy = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Close", hitSlop: 10 }) });
    const frames = new Map<any, number[]>([[iconButton, [0, 0, 24, 24]], [labelled, [0, 50, 200, 48]], [labelled.child, [0, 50, 40, 20]], [roomy, [0, 120, 30, 30]]]);
    const { issues } = audit(screen([iconButton, labelled, roomy], frames), { minTarget: 44 });
    const rules = (fiber: any) => issues.filter((i) => i.frame && i.frame.y === frames.get(fiber)![1] && i.element === "RCTView").map((i) => i.rule).sort();
    // 24×24: meets the required minimum, below the platform recommendation.
    expect(rules(iconButton)).toEqual(["missing-label", "missing-role", "small-target"]);
    expect(issues.find((i) => i.rule === "small-target")!.severity).toBe("info");
    // Labelled by its text, has a role, 48 high: fine.
    expect(rules(labelled)).toEqual([]);
    // 30 + 2×10 hitSlop = 50: large enough.
    expect(rules(roomy)).toEqual([]);
    expect(issues.find((i) => i.rule === "missing-label")!.owners.map((o) => o.name)).toEqual(["Screen"]);
  });

  it("points at the element the owning component created", () => {
    const screenComponent = node({ tag: 0, type: function Screen() {}, memoizedProps: {} });
    const button = node({ tag: 0, type: { displayName: "Button" }, _debugOwner: screenComponent, _debugStack: { stack: "Error\n    at Screen (http://x/screen.bundle:20:5)" } });
    const touchable = node({ tag: 0, type: { displayName: "TouchableOpacity" }, _debugOwner: button });
    const view = node({ memoizedProps: press(), _debugOwner: touchable });
    link(screenComponent, [button]);
    link(button, [touchable]);
    link(touchable, [view]);
    const frames = new Map<any, number[]>([[view, [0, 0, 20, 20]]]);
    const { issues } = audit(screen([screenComponent], frames), { minTarget: 44 });
    const issue = issues.find((i) => i.rule === "missing-label")!;
    expect(issue.owners[0].name).toBe("Screen");
    expect(issue.site.stack).toContain("screen.bundle:20:5");
  });

  it("reports low contrast only against a known opaque background", () => {
    const card = node({ memoizedProps: { style: { backgroundColor: "#eeeeee" } } });
    const faint = node({ type: "RCTText", memoizedProps: { style: { color: "#aaaaaa", fontSize: 14 } } });
    const strong = node({ type: "RCTText", memoizedProps: { style: [{ color: "#222" }] } });
    const glass = node({ memoizedProps: { style: { backgroundColor: "rgba(0,0,0,0.3)" } } });
    const overGlass = node({ type: "RCTText", memoizedProps: { style: { color: "#999999" } } });
    link(card, [faint, strong]);
    link(faint, [text("Hint")]);
    link(strong, [text("Title")]);
    link(glass, [overGlass]);
    link(overGlass, [text("Caption")]);
    const frames = new Map<any, number[]>([[card, [0, 0, 400, 100]], [faint, [0, 10, 100, 20]], [strong, [0, 40, 100, 20]], [glass, [0, 200, 400, 50]], [overGlass, [0, 210, 100, 20]]]);
    const { issues } = audit(screen([card, glass], frames), { minTarget: 44 });
    const contrast = issues.filter((i) => i.rule === "low-contrast");
    expect(contrast).toHaveLength(1);
    expect(contrast[0].frame!.y).toBe(10);
    expect(contrast[0].message).toContain(":1");
  });

  it("reports fixed-size text and unlabeled images; screen-reader checks skip hidden and decorative ones", () => {
    const fixed = node({ type: "RCTText", memoizedProps: { allowFontScaling: false } });
    link(fixed, [text("Tiny")]);
    const photo = node({ type: "ViewManagerAdapter_ExpoImage", memoizedProps: {} });
    const decorative = node({ type: "RCTImageView", memoizedProps: { accessible: false } });
    const hiddenGroup = node({ memoizedProps: { accessibilityElementsHidden: true } });
    const hiddenButton = node({ memoizedProps: press() });
    link(hiddenGroup, [hiddenButton]);
    const offscreen = node({ memoizedProps: press() });
    const frames = new Map<any, number[]>([[fixed, [0, 0, 50, 20]], [photo, [0, 40, 100, 100]], [decorative, [0, 150, 100, 100]], [hiddenGroup, [0, 300, 100, 100]], [hiddenButton, [0, 300, 20, 20]], [offscreen, [0, 2000, 20, 20]]]);
    const { issues } = audit(screen([fixed, photo, decorative, hiddenGroup, offscreen], frames), { minTarget: 44 });
    // The button hidden from screen readers is still too small to tap comfortably.
    // Hidden from screen readers yet still tappable, and too small to tap comfortably.
    expect(issues.map((i) => [i.rule, i.element]).sort()).toEqual([
      ["hidden-interactive", "RCTView"],
      ["image-label", "ViewManagerAdapter_ExpoImage"],
      ["no-font-scaling", "RCTText"],
      ["target-size", "RCTView"],
    ]);
  });

  it("checks the contrast of text inside a button (not a separate screen-reader element)", () => {
    const button = node({ memoizedProps: press({ accessibilityRole: "button", style: [{ backgroundColor: "#2196F3" }] }) });
    const caption = node({ type: "RCTText", memoizedProps: { accessible: false, style: [{ color: "white", fontWeight: "500" }] } });
    link(button, [caption]);
    link(caption, [text("CLICK ME")]);
    const frames = new Map<any, number[]>([[button, [0, 0, 120, 48]], [caption, [8, 12, 100, 20]]]);
    const { issues } = audit(screen([button], frames), { minTarget: 48 });
    expect(issues.map((i) => i.rule)).toEqual(["low-contrast"]);
  });
  it("keeps only issues of elements a touch would reach (not hidden tabs or covered views)", async () => {
    const visibleTab = node({ memoizedProps: {} });
    const hiddenTab = node({ memoizedProps: {} });
    const shown = node({ memoizedProps: press() });
    const behind = node({ memoizedProps: press() });
    link(visibleTab, [shown]);
    link(hiddenTab, [behind]);
    const frames = new Map<any, number[]>([[visibleTab, [0, 0, 400, 800]], [hiddenTab, [0, 0, 400, 800]], [shown, [10, 10, 20, 20]], [behind, [10, 10, 20, 20]]]);
    const global: any = screen([visibleTab, hiddenTab], frames);
    // The renderer's hit test answers the visible tab's element at any point.
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers = new Map([[1, {
      rendererConfig: { getInspectorDataForViewAtPoint: (_root: any, _x: number, _y: number, cb: (d: any) => void) => cb({ closestInstance: shown, hierarchy: [{ name: "View" }] }) },
    }]]);
    const all = audit(global, { minTarget: 44 }).issues;
    expect(new Set(all.map((i) => i.frame && i.id)).size).toBe(2);
    const { issues } = await auditVisible(global, { minTarget: 44 });
    expect(issues.length).toBeGreaterThan(0);
    expect(new Set(issues.map((i) => i.id))).toEqual(new Set([idOf(shown)]));
  });

  it("keeps images and text whose hit test answers with their container on the same screen", async () => {
    const tabs = node({ type: "RNSTabsHostIOS", memoizedProps: {} });
    const activeScreen = node({ type: "RNSTabsScreenIOS", memoizedProps: {} });
    const inactiveScreen = node({ type: "RNSTabsScreenIOS", memoizedProps: {} });
    const card = node({ memoizedProps: {} });
    const photo = node({ type: "RCTImageView", memoizedProps: {} });
    const hiddenPhoto = node({ type: "RCTImageView", memoizedProps: {} });
    link(tabs, [activeScreen, inactiveScreen]);
    link(activeScreen, [card]);
    link(card, [photo]);
    link(inactiveScreen, [hiddenPhoto]);
    const frames = new Map<any, number[]>([[tabs, [0, 0, 400, 800]], [activeScreen, [0, 0, 400, 800]], [inactiveScreen, [0, 0, 400, 800]],
      [card, [0, 0, 400, 300]], [photo, [10, 10, 100, 100]], [hiddenPhoto, [10, 10, 100, 100]]]);
    const global: any = screen([tabs], frames);
    // Images are not touch targets: the hit test answers with the card around the visible one.
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers = new Map([[1, {
      rendererConfig: { getInspectorDataForViewAtPoint: (_r: any, _x: number, _y: number, cb: (d: any) => void) => cb({ closestInstance: card, hierarchy: [{ name: "View" }] }) },
    }]]);
    const { issues } = await auditVisible(global, { minTarget: 44 });
    expect(issues.map((i) => i.id)).toEqual([idOf(photo)]);
  });
  it("requires 24×24 targets and checks that labels contain the visible text", () => {
    const tiny = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Close" }) });
    const mislabeled = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Submit form" }) });
    link(mislabeled, [node({ type: "RCTText", memoizedProps: {} })]);
    link(mislabeled.child, [text("Save")]);
    const extended = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Save draft", hitSlop: { top: 10, bottom: 10, left: 10, right: 10 } }) });
    link(extended, [node({ type: "RCTText", memoizedProps: {} })]);
    link(extended.child, [text("save  DRAFT")]);
    const frames = new Map<any, number[]>([[tiny, [0, 0, 16, 16]], [mislabeled, [0, 100, 200, 48]], [extended, [0, 200, 20, 20]]]);
    const { issues } = audit(screen([tiny, mislabeled, extended], frames), { minTarget: 44 });
    const at = (y: number) => issues.filter((i) => i.frame?.y === y && i.element === "RCTView").map((i) => `${i.rule}:${i.severity}`).sort();
    expect(at(0)).toEqual(["target-size:warning"]);
    expect(at(100)).toEqual(["label-in-name:error"]);
    // 20 + 20 of hitSlop clears 24 but not 44; the label contains the visible text (case, spacing).
    expect(at(200)).toEqual(["small-target:info"]);
    expect(labelContainsText("Save draft now", "SAVE  draft")).toBe(true);
  });
  describe("screen reader model", () => {
    const textNode = (value: string, props: any = {}) => {
      const t = node({ type: "RCTText", memoizedProps: props });
      link(t, [text(value)]);
      return t;
    };

    it("lists focus stops in order with each platform's announcement", () => {
      const title = textNode("Settings", { accessibilityRole: "header" });
      const toggle = node({ memoizedProps: press({ accessibilityRole: "switch", accessibilityLabel: "Wi-Fi", accessibilityState: { checked: true } }) });
      const slider = node({ memoizedProps: { accessible: true, accessibilityRole: "adjustable", accessibilityLabel: "Volume", accessibilityValue: { min: 0, max: 10, now: 5 } } });
      const save = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityHint: "Saves your changes", "aria-disabled": true }) });
      link(save, [textNode("Save")]);
      const frames = new Map<any, number[]>([[title, [0, 0, 200, 30]], [toggle, [0, 40, 300, 48]], [slider, [0, 100, 300, 48]], [save, [0, 160, 120, 48]], [save.child, [10, 170, 50, 20]]]);
      const ios = audit(screen([title, toggle, slider, save], frames), { minTarget: 44, platform: "ios" });
      expect(ios.focus.map((f) => f.announcement)).toEqual([
        "Settings, heading",
        "Wi-Fi, switch button, on",
        "Volume, 50%, adjustable",
        "Save, button, dimmed, Saves your changes",
      ]);
      const android = audit(screen([title, toggle, slider, save], frames), { minTarget: 48, platform: "android" });
      expect(android.focus.map((f) => f.announcement)).toEqual([
        "Settings, Heading",
        "Wi-Fi, Switch, On",
        "Volume, 50%, Slider",
        "Save, Button, Disabled, Saves your changes",
      ]);
      // The button's text is read with the button, not as a separate stop.
      expect(ios.focus).toHaveLength(4);
    });

    it("reads Android text marked accessible={false} (TalkBack), but not on iOS (VoiceOver)", () => {
      const plain = textNode("Hello", { accessible: false });
      const hidden = textNode("Secret", { accessible: false, importantForAccessibility: "no" });
      const frames = new Map<any, number[]>([[plain, [0, 0, 100, 20]], [hidden, [0, 30, 100, 20]]]);
      expect(audit(screen([plain, hidden], frames), { minTarget: 48, platform: "android" }).focus.map((f) => f.label)).toEqual(["Hello"]);
      expect(audit(screen([plain, hidden], frames), { minTarget: 44, platform: "ios" }).focus).toEqual([]);
    });

    it("flags large text that is not announced as a heading, whatever its accessible flag", () => {
      const title = textNode("Welcome to Expo", { accessible: true, style: [{ overflow: "hidden" }, [[{ fontSize: 48, fontWeight: 600 }], { fontWeight: "600" }]] });
      const marked = textNode("Settings", { accessible: true, accessibilityRole: "header", style: { fontSize: 32, fontWeight: "bold" } });
      const frames = new Map<any, number[]>([[title, [0, 0, 300, 60]], [marked, [0, 80, 300, 40]]]);
      const { issues } = audit(screen([title, marked], frames), { minTarget: 44 });
      expect(issues.filter((i) => i.rule === "heading-not-marked").map((i) => i.frame!.y)).toEqual([0]);
    });

    it("finds nested and hidden interactive elements and missing states", () => {
      const card = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Open article" }) });
      const like = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Like" }) });
      link(card, [like]);
      const checkbox = node({ memoizedProps: press({ accessibilityRole: "checkbox", accessibilityLabel: "Accept terms" }) });
      const tab = node({ memoizedProps: press({ accessibilityRole: "tab", accessibilityLabel: "Home" }) });
      const frames = new Map<any, number[]>([[card, [0, 0, 300, 100]], [like, [250, 10, 48, 48]], [checkbox, [0, 120, 200, 48]], [tab, [0, 200, 100, 48]]]);
      const { issues, focus } = audit(screen([card, checkbox, tab], frames), { minTarget: 44 });
      const rules = issues.map((i) => `${i.rule}:${i.severity}`).sort();
      expect(rules).toEqual(["missing-state:error", "missing-state:warning", "nested-interactive:error"]);
      expect(focus.map((f) => f.label)).toEqual(["Open article", "Accept terms", "Home"]);
    });

    it("checks text fields, generic labels, role words, headings and font scaling caps", () => {
      const field = node({ type: "RCTSinglelineTextInputView", memoizedProps: { placeholder: "Email" } });
      const bare = node({ type: "AndroidTextInput", memoizedProps: {} });
      const icon = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "icon" }) });
      const named = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Save button" }) });
      const big = textNode("Welcome back", { style: { fontSize: 32, fontWeight: "bold" } });
      const capped = textNode("Fine print", { maxFontSizeMultiplier: 1.3 });
      const frames = new Map<any, number[]>([[field, [0, 0, 300, 48]], [bare, [0, 60, 300, 48]], [icon, [0, 120, 48, 48]], [named, [0, 180, 120, 48]], [big, [0, 240, 300, 40]], [capped, [0, 300, 100, 20]]]);
      const { issues } = audit(screen([field, bare, icon, named, big, capped], frames), { minTarget: 44 });
      expect(issues.map((i) => i.rule).sort()).toEqual([
        "heading-not-marked", "input-label", "input-purpose", "max-font-scale", "placeholder-label", "role-in-label", "uninformative-label",
      ]);
    });

    it("reports reading order against the visual order, and repeated announcements", () => {
      const stop = (order: number, label: string, frame: number[]) => ({
        order, id: order, element: "RCTView", owners: [], site: {}, label, role: null, states: [], value: null, hint: null, announcement: label, interactive: false,
        frame: { x: frame[0], y: frame[1], width: frame[2], height: frame[3] },
      });
      const issues = sequenceIssues([stop(1, "Footer", [0, 700, 400, 40]), stop(2, "Title", [0, 10, 400, 40]), stop(3, "Title", [0, 60, 400, 40])]);
      expect(issues.map((i) => `${i.rule}:${i.id}`)).toEqual(["reading-order:2", "duplicate-announcement:3"]);
    });
  });
  it("reports controls keyboards skip on Android (focusable={false}, tabIndex={-1})", () => {
    const skipped = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Skip", focusable: false }) });
    const ok = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Next", focusable: true }) });
    const frames = new Map<any, number[]>([[skipped, [0, 0, 200, 48]], [ok, [0, 60, 200, 48]]]);
    const android = audit(screen([skipped, ok], frames), { minTarget: 48, platform: "android" }).issues.filter((i) => i.rule === "keyboard-unreachable");
    expect(android.map((i) => i.frame!.y)).toEqual([0]);
    expect(android[0].severity).toBe("error");
    // iOS ignores focusable: Full Keyboard Access and Switch Control follow accessibility elements.
    expect(audit(screen([skipped, ok], frames), { minTarget: 44, platform: "ios" }).issues.filter((i) => i.rule === "keyboard-unreachable")).toEqual([]);
  });

  it("reports panels that opened without the app moving focus into them", () => {
    resetRecords();
    const sheet = node({ memoizedProps: { style: { position: "absolute", left: 0, right: 0, bottom: 0, height: 300, backgroundColor: "#ffffff" } } });
    const close = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Close" }) });
    link(sheet, [close]);
    const frames = new Map<any, number[]>([[sheet, [0, 500, 400, 300]], [close, [20, 520, 200, 48]]]);
    const global = screen([sheet], frames);
    const rootHost = global.__REACT_DEVTOOLS_GLOBAL_HOOK__.getFiberRoots().values().next().value!.current.child;
    const t0 = Date.now() - 10_000;
    markSeen(rootHost, t0);
    // Present from the start: part of the screen, not something that opened.
    markSeen(sheet, t0);
    expect(audit(global, { minTarget: 44 }).issues.filter((i) => i.rule === "focus-not-moved")).toEqual([]);
    // Opened 2 s after the screen, focus left where it was.
    markSeen(sheet, t0 + 2000);
    const found = audit(global, { minTarget: 44 }).issues.filter((i) => i.rule === "focus-not-moved");
    expect(found.map((i) => i.frame!.y)).toEqual([500]);
    // The app moved focus after it opened.
    recordFocusMove(null, t0 + 2100);
    expect(audit(global, { minTarget: 44 }).issues.filter((i) => i.rule === "focus-not-moved")).toEqual([]);
    resetRecords();
  });

  it("reports custom sliders screen readers cannot adjust", () => {
    const bare = node({ memoizedProps: { accessible: true, accessibilityRole: "adjustable", accessibilityLabel: "Volume" } });
    const done = node({ memoizedProps: { accessible: true, accessibilityRole: "adjustable", accessibilityLabel: "Speed", accessibilityValue: { min: 0, max: 10, now: 3 },
      accessibilityActions: [{ name: "increment" }, { name: "decrement" }], onAccessibilityAction: () => {} } });
    const native = node({ type: "RNCSlider", memoizedProps: { accessible: true, accessibilityRole: "adjustable", accessibilityLabel: "Brightness" } });
    const frames = new Map<any, number[]>([[bare, [0, 0, 300, 48]], [done, [0, 60, 300, 48]], [native, [0, 120, 300, 48]]]);
    const { issues } = audit(screen([bare, done, native], frames), { minTarget: 44 });
    const at = (y: number) => issues.filter((i) => i.frame?.y === y && (i.rule === "adjustable-no-actions" || i.rule === "missing-state")).map((i) => i.rule).sort();
    expect(at(0)).toEqual(["adjustable-no-actions", "missing-state"]);
    expect(at(60)).toEqual([]);
    expect(at(120)).toEqual([]);
  });

  it("reports links told apart from the text by colour only", () => {
    const paragraph = (span: any) => {
      const p = node({ type: "RCTText", memoizedProps: { style: { color: "#000000", fontSize: 16 } } });
      link(p, [text("Read the "), span, text(" first.")]);
      return p;
    };
    const span = (style: any) => {
      const v = node({ type: "RCTVirtualText", memoizedProps: { accessibilityRole: "link", onPress: () => {}, style } });
      link(v, [text("terms")]);
      return v;
    };
    const plain = paragraph(span({ color: "#0645ad" }));
    const underlined = paragraph(span({ color: "#0645ad", textDecorationLine: "underline" }));
    const bold = paragraph(span({ color: "#0645ad", fontWeight: "bold" }));
    const frames = new Map<any, number[]>([[plain, [0, 0, 300, 20]], [underlined, [0, 40, 300, 20]], [bold, [0, 80, 300, 20]]]);
    const found = audit(screen([plain, underlined, bold], frames), { minTarget: 44 }).issues.filter((i) => i.rule === "link-colour-only");
    expect(found.map((i) => i.frame!.y)).toEqual([0]);
    expect(found[0].message).toContain('"terms"');
  });

  it("reports messages removed less than five seconds after they appeared", () => {
    resetRecords();
    const toast = node({ memoizedProps: { style: { position: "absolute", bottom: 40, left: 20, right: 20, height: 48 } } });
    const label = node({ type: "RCTText", memoizedProps: {} });
    link(label, [text("Message sent")]);
    link(toast, [label]);
    const body = node({ type: "RCTText", memoizedProps: {} });
    link(body, [text("Inbox")]);
    const frames = new Map<any, number[]>([[toast, [20, 700, 360, 48]], [label, [30, 710, 200, 20]], [body, [0, 100, 200, 20]]]);
    const global = screen([body, toast], frames);
    recordTexts(global);
    // The toast goes away; the screen stays.
    const component = body.return;
    link(component, [body]);
    recordTexts(global);
    const found = audit(global, { minTarget: 44 }).issues.filter((i) => i.rule === "message-too-fast");
    expect(found.length).toBe(1);
    expect(found[0].message).toContain('"Message sent" was shown for 0.0 s');
    resetRecords();
  });

  it("leaves out the content of inactive tabs and stack screens", () => {
    const host = node({ type: "RNSTabsHostIOS", memoizedProps: { navStateRequest: { selectedScreenKey: "index" } } });
    const active = node({ type: "RNSTabsScreenIOS", memoizedProps: { screenKey: "index" } });
    const inactive = node({ type: "RNSTabsScreenIOS", memoizedProps: { screenKey: "explore" } });
    const stale = node({ type: "RNSScreen", memoizedProps: { activityState: 0 } });
    const shown = node({ memoizedProps: press() });
    const tabbed = node({ memoizedProps: press() });
    const stacked = node({ memoizedProps: press() });
    link(host, [active, inactive]);
    link(active, [shown]);
    link(inactive, [tabbed]);
    link(stale, [stacked]);
    const frames = new Map<any, number[]>([[host, [0, 0, 400, 800]], [active, [0, 0, 400, 800]], [inactive, [0, 0, 400, 800]], [stale, [0, 0, 400, 800]],
      [shown, [0, 0, 20, 20]], [tabbed, [0, 40, 20, 20]], [stacked, [0, 80, 20, 20]]]);
    const { issues } = audit(screen([host, stale], frames), { minTarget: 44 });
    expect(new Set(issues.map((i) => i.frame!.y))).toEqual(new Set([0]));
  });
  describe("screen reader rules", () => {
    const paragraph = (...children: any[]) => link(node({ type: "RCTText", memoizedProps: {} }), children);
    const span = (value: string, props: any) => link(node({ type: "RCTVirtualText", memoizedProps: props }), [text(value)]);
    const rulesOf = (issues: any[]) => issues.map((i) => i.rule).sort();

    it("finds tappable spans inside a paragraph that are not links", () => {
      const p1 = paragraph(text("Read the "), span("terms", { onPress: () => {}, accessibilityRole: "button" }));
      const p2 = paragraph(text("See "), span("docs", { onPress: () => {}, accessibilityRole: "link" }));
      const p3 = paragraph(text("Or "), span("help", { onPress: () => {}, accessibilityRole: "text" }));
      const frames = new Map<any, number[]>([[p1, [0, 0, 300, 20]], [p2, [0, 40, 300, 20]], [p3, [0, 80, 300, 20]]]);
      const global = screen([p1, p2, p3], frames);
      const inline = (platform: "ios" | "android") => audit(global, { minTarget: 44, platform }).issues.filter((i) => i.rule === "inline-link");
      // A button span is its own element on iOS, not on Android; a link span on both.
      expect(inline("ios").map((i) => i.frame!.y)).toEqual([80]);
      expect(inline("android").map((i) => i.frame!.y).sort()).toEqual([0, 80]);
      expect(inline("android")[0].message).toContain("TalkBack");
    });

    it("finds views that respond to touch but are not accessible, and drag gestures without actions", () => {
      const touchOnly = node({ memoizedProps: { onStartShouldSetResponder: () => true, onResponderRelease: () => {} } });
      const pan = node({ memoizedProps: { onMoveShouldSetResponder: () => true } });
      const panWithActions = node({ memoizedProps: { onMoveShouldSetResponder: () => true, accessibilityActions: [{ name: "delete" }] } });
      const backdrop = node({ memoizedProps: { onStartShouldSetResponder: () => true } }); // full screen: dismisses, not a control
      const frames = new Map<any, number[]>([[touchOnly, [0, 0, 100, 40]], [pan, [0, 60, 100, 40]], [panWithActions, [0, 120, 100, 40]], [backdrop, [0, 0, 400, 800]]]);
      const { issues } = audit(screen([touchOnly, pan, panWithActions, backdrop], frames), { minTarget: 44 });
      const at = (y: number) => issues.filter((i) => i.frame?.y === y && ["touch-only", "gesture-only"].includes(i.rule)).map((i) => i.rule);
      expect(at(0)).toEqual(["touch-only"]);
      expect(at(60)).toEqual(["gesture-only"]);
      expect(at(120)).toEqual([]);
    });

    it("finds swipeable rows without accessibility actions", () => {
      const row = node({ tag: 1, type: function Swipeable() {}, memoizedProps: {} });
      const content = node({ memoizedProps: {} });
      link(row, [content]);
      const frames = new Map<any, number[]>([[content, [0, 0, 400, 60]]]);
      const { issues } = audit(screen([row], frames), { minTarget: 44 });
      expect(issues.filter((i) => i.rule === "gesture-only").map((i) => i.message)[0]).toContain("Swipeable");
    });

    it("finds full-screen overlays that leave the content behind readable", () => {
      const behind = node({ memoizedProps: press({ accessibilityLabel: "Buy", accessibilityRole: "button" }) });
      const overlay = node({ memoizedProps: { style: { position: "absolute", backgroundColor: "rgba(0,0,0,0.5)" } } });
      const dialogButton = node({ memoizedProps: press({ accessibilityLabel: "OK", accessibilityRole: "button" }) });
      link(overlay, [dialogButton]);
      const modal = node({ memoizedProps: { accessibilityViewIsModal: true, style: { position: "absolute", backgroundColor: "rgba(0,0,0,0.5)" } } });
      const frames = new Map<any, number[]>([[behind, [0, 0, 100, 48]], [overlay, [0, 0, 400, 800]], [dialogButton, [100, 400, 100, 48]], [modal, [0, 0, 400, 800]]]);
      const { issues } = audit(screen([behind, overlay, modal], frames), { minTarget: 44 });
      const found = issues.filter((i) => i.rule === "overlay-not-modal");
      expect(found.length).toBe(1);
      expect(found[0].message).toContain("1 element behind");
    });

    it("names icon buttons by their icon's label", () => {
      const close = node({ memoizedProps: press({ accessibilityRole: "button" }) });
      link(close, [node({ type: "RCTImageView", memoizedProps: { accessibilityLabel: "Close" } })]);
      const frames = new Map<any, number[]>([[close, [0, 0, 48, 48]]]);
      const { issues, focus } = audit(screen([close], frames), { minTarget: 44 });
      expect(issues.filter((i) => i.rule === "missing-label")).toEqual([]);
      expect(focus[0].announcement).toContain("Close");
    });

    it("reports a screen without a title once, for the whole screen", async () => {
      const button = node({ memoizedProps: press({ accessibilityLabel: "Go", accessibilityRole: "button" }) });
      const frames = new Map<any, number[]>([[button, [0, 0, 100, 48]]]);
      const global: any = screen([button], frames);
      global.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers = new Map([[1, {
        rendererConfig: { getInspectorDataForViewAtPoint: (_r: any, _x: number, _y: number, cb: (d: any) => void) => cb({ closestInstance: button, hierarchy: [{ name: "View" }] }) },
      }]]);
      expect(audit(global, { minTarget: 44 }).issues.filter((i) => i.rule === "screen-title")).toEqual([]);
      expect((await auditVisible(global, { minTarget: 44 })).issues.filter((i) => i.rule === "screen-title").length).toBe(1);
      const header = node({ type: "RNSScreenStackHeaderConfig", memoizedProps: { title: "Settings" } });
      const titled: any = screen([header, button], frames);
      titled.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers = global.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers;
      expect((await auditVisible(titled, { minTarget: 44 })).issues.filter((i) => i.rule === "screen-title")).toEqual([]);
    });

    it("finds text that changed without being announced", () => {
      const counter = paragraph(text("0 items"));
      const live = node({ memoizedProps: { accessibilityLiveRegion: "polite" } });
      const status = paragraph(text("Idle"));
      link(live, [status]);
      const frames = new Map<any, number[]>([[counter, [0, 0, 200, 20]], [status, [0, 40, 200, 20]]]);
      const global: any = screen([counter, live], frames);
      recordTexts(global);
      counter.child.memoizedProps = "3 items";
      status.child.memoizedProps = "Saved";
      recordTexts(global);
      const { issues } = audit(global, { minTarget: 44, platform: "android" });
      const changed = issues.filter((i) => i.rule === "status-not-announced");
      expect(changed.length).toBe(1);
      expect(changed[0].message).toContain('"0 items" to "3 items"');
      expect(rulesOf(changed)).toEqual(["status-not-announced"]);
    });
  });
  describe("forms", () => {
    const field = (props: any) => node({ type: "RCTSinglelineTextInputView", memoizedProps: { accessibilityLabel: "Field", ...props } });
    const label = (value: string, color: string) => link(node({ type: "RCTText", memoizedProps: { style: { color } } }), [text(value)]);
    const rules = (issues: any[], rule: string) => issues.filter((i) => i.rule === rule);

    it("recognises what a field asks for and red error colours", () => {
      expect(inputPurpose({ secureTextEntry: true })).toBeNull();
      expect(inputPurpose({ accessibilityLabel: "E-mail address" })).toBe("email");
      expect(inputPurpose({ placeholder: "Code postal" })).toBe("postal-code");
      expect(inputPurpose({ placeholder: "Search" })).toBeNull();
      expect(isErrorColor(parseColor("#dc2626"))).toBe(true);
      expect(isErrorColor(parseColor("#b00020"))).toBe(true);
      expect(isErrorColor(parseColor("#f97316"))).toBe(false); // orange
      expect(isErrorColor(parseColor("#fecaca"))).toBe(false); // pale pink
      expect(isErrorColor(parseColor("#6b7280"))).toBe(false);
    });

    it("asks fields to declare their purpose with the platform's prop", () => {
      const email = field({ keyboardType: "email-address" });
      const declaredIos = field({ keyboardType: "email-address", textContentType: "emailAddress" });
      const declaredAndroid = field({ accessibilityLabel: "Phone", autoComplete: "tel" });
      const frames = new Map<any, number[]>([[email, [0, 0, 300, 44]], [declaredIos, [0, 100, 300, 44]], [declaredAndroid, [0, 200, 300, 44]]]);
      const global = screen([email, declaredIos, declaredAndroid], frames);
      const at = (platform: "ios" | "android") => rules(audit(global, { minTarget: 44, platform }).issues, "input-purpose").map((i) => i.frame!.y);
      expect(at("ios")).toEqual([0, 200]);
      expect(at("android")).toEqual([0, 100]);
    });

    it("finds errors shown only by colour, and error text screen readers are not told", () => {
      const redOnly = field({ style: { borderWidth: 1, borderColor: "#dc2626" } });
      const withText = field({ style: { borderWidth: 1, borderColor: "#dc2626" } });
      const error = label("Enter a valid email", "#dc2626");
      const hinted = field({ accessibilityHint: "Enter a valid email" });
      const hintedError = label("Enter a valid email", "#dc2626");
      const live = node({ memoizedProps: { accessibilityLiveRegion: "polite" } });
      const liveField = field({});
      const liveError = label("Required", "#dc2626");
      link(live, [liveError]);
      const frames = new Map<any, number[]>([
        [redOnly, [0, 0, 300, 44]],
        [withText, [0, 100, 300, 44]], [error, [0, 148, 200, 18]],
        [hinted, [0, 200, 300, 44]], [hintedError, [0, 248, 200, 18]],
        [liveField, [0, 300, 300, 44]], [liveError, [0, 348, 200, 18]],
      ]);
      const { issues } = audit(screen([redOnly, withText, error, hinted, hintedError, liveField, live], frames), { minTarget: 44 });
      expect(rules(issues, "error-colour-only").map((i) => i.frame!.y)).toEqual([0]);
      expect(rules(issues, "error-not-announced").map((i) => i.frame!.y)).toEqual([148]);
    });
  });
});

describe("last checks", () => {
  it("reports actions that run when the finger goes down", () => {
    const pressable = (props: any) => node({ tag: 0, type: { displayName: "Pressable" }, memoizedProps: props });
    const down = pressable({ onPressIn: () => {} });
    const both = pressable({ onPressIn: () => {}, onPress: () => {} });
    const downView = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Record" }) });
    const bothView = node({ memoizedProps: press({ accessibilityRole: "button", accessibilityLabel: "Send" }) });
    link(down, [downView]);
    link(both, [bothView]);
    const raw = node({ memoizedProps: { onTouchStart: () => {} } });
    const frames = new Map<any, number[]>([[downView, [0, 0, 200, 48]], [bothView, [0, 60, 200, 48]], [raw, [0, 120, 200, 48]]]);
    const issues = audit(screen([down, both, raw], frames), { minTarget: 44 }).issues.filter((i) => i.rule === "pointer-down");
    expect(issues.map((i) => i.frame!.y)).toEqual([0, 120]);
  });

  it("checks icons and outlined controls against 3:1, and sends text over images to be measured", () => {
    const icon = node({ type: "RCTImageView", memoizedProps: { accessibilityLabel: "Favourite", tintColor: "#dddddd" } });
    const darkIcon = node({ type: "RCTImageView", memoizedProps: { accessibilityLabel: "Share", tintColor: "#333333" } });
    const box = node({ memoizedProps: press({ accessibilityRole: "checkbox", accessibilityLabel: "Remember me", accessibilityState: { checked: false }, style: { borderWidth: 2, borderColor: "#eeeeee" } }) });
    const glyph = node({ type: "RCTText", memoizedProps: { style: { color: "#cccccc", fontFamily: "Ionicons", fontSize: 24 } } });
    link(glyph, [text("")]);
    const photo = node({ type: "RCTImageView", memoizedProps: {} });
    const caption = node({ type: "RCTText", memoizedProps: { style: { color: "#ffffff", fontSize: 16 } } });
    link(caption, [text("Sunset")]);
    const frames = new Map<any, number[]>([[icon, [0, 0, 24, 24]], [darkIcon, [40, 0, 24, 24]], [box, [0, 40, 24, 24]], [glyph, [0, 80, 24, 24]], [photo, [0, 200, 400, 200]], [caption, [16, 360, 100, 20]]]);
    const result = audit(screen([icon, darkIcon, box, glyph, photo, caption], frames), { minTarget: 44 });
    const nonText = result.issues.filter((i) => i.rule === "non-text-contrast");
    expect(nonText.map((i) => i.frame!.y).sort((a, b) => a - b)).toEqual([0, 40, 80]);
    expect(nonText.find((i) => i.frame!.y === 80)!.message).toContain("icon");
    // The caption over the photo: its background is only known from the screen.
    expect(result.issues.filter((i) => i.rule === "low-contrast")).toEqual([]);
    expect(result.pixelChecks!.map((c) => [c.text, c.behind, c.needed])).toEqual([["Sunset", "image", 4.5]]);
  });

  it("reports video playing sound by itself without a control", () => {
    const player = (p: any) => ({ status: "readyToPlay", availableSubtitleTracks: [], availableAudioTracks: [{}], playing: true, muted: false, volume: 1, loop: true, duration: 10, ...p });
    const video = (props: any) => {
      const composite = node({ tag: 0, type: { displayName: "VideoView" }, memoizedProps: props });
      const host = node({ type: "ExpoVideoView", memoizedProps: {} });
      link(composite, [host]);
      return { composite, host };
    };
    const loud = video({ player: player({}), nativeControls: false });
    const muted = video({ player: player({ muted: true }), nativeControls: false });
    const controlled = video({ player: player({}) });
    const frames = new Map<any, number[]>([[loud.host, [0, 0, 200, 100]], [muted.host, [0, 120, 200, 100]], [controlled.host, [0, 240, 200, 100]]]);
    const issues = audit(screen([loud.composite, muted.composite, controlled.composite], frames), { minTarget: 44 }).issues.filter((i) => i.rule === "audio-autoplay");
    expect(issues.map((i) => [i.frame!.y, i.severity])).toEqual([[0, "error"]]);
  });
});
