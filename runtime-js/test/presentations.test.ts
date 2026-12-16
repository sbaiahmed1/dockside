import { describe, expect, it } from "vitest";
import type { Fiber } from "../src/fiber";
import { inspectAt, presentedOffset } from "../src/inspector";
import { nativeAt, presentationShowing, presentations, saysLabel, wrapPresenters } from "../src/presentations";
import { idOf } from "../src/tree";

function fiber(partial: Partial<Fiber>): Fiber {
  return { tag: 0, type: null, stateNode: null, return: null, child: null, sibling: null, ...partial } as Fiber;
}

const box = (x: number, y: number, width: number, height: number) => ({ getBoundingClientRect: () => ({ x, y, width, height }) });

function host(type: string, instance: any, props: any = {}, partial: Partial<Fiber> = {}) {
  return fiber({ tag: 5, type, memoizedProps: props, stateNode: { node: {}, canonical: { publicInstance: instance } }, ...partial } as any);
}

function link(parent: Fiber, ...children: Fiber[]) {
  parent.child = children[0] ?? null;
  children.forEach((c, i) => {
    c.return = parent;
    c.sibling = children[i + 1] ?? null;
  });
}

/** An app on a 400×800 screen; [build] puts host views under its root view. */
function app(build: (rootHost: Fiber) => void, hit?: (x: number, y: number) => any) {
  const rootView: any = box(0, 0, 400, 800);
  const rootHost = host("RCTView", rootView);
  rootView.__internalInstanceHandle = rootHost;
  const rootFiber = fiber({ tag: 3 });
  link(rootFiber, rootHost);
  build(rootHost);
  const asked: number[][] = [];
  const hook = {
    renderers: new Map([[1, {
      rendererConfig: {
        getInspectorDataForViewAtPoint: (_root: any, x: number, y: number, cb: (d: any) => void) => {
          asked.push([x, y]);
          cb(hit?.(x, y) ?? null);
        },
      },
    }]]),
    getFiberRoots: () => new Set([{ current: rootFiber }]),
  };
  return { global: { __REACT_DEVTOOLS_GLOBAL_HOOK__: hook } as any, asked };
}

describe("presented sheets", () => {
  it("places a page sheet at the bottom of a phone screen and a narrower sheet in the middle", () => {
    const screen = { width: 400, height: 800 };
    expect(presentedOffset({ x: 0, y: 0, width: 400, height: 740 }, screen)).toEqual({ x: 0, y: 60 });
    expect(presentedOffset({ x: 0, y: 0, width: 300, height: 500 }, screen)).toEqual({ x: 50, y: 150 });
    expect(presentedOffset({ x: 0, y: 0, width: 400, height: 800 }, screen)).toEqual({ x: 0, y: 0 });
  });

  it("inspects a page sheet in its own coordinates and outlines the view where iOS shows it", async () => {
    const text = host("RCTText", box(150, 400, 100, 20));
    const { global, asked } = app((root) => {
      const sheet = host("RNSModalScreen", box(0, 0, 400, 740));
      link(root, sheet);
      link(sheet, text);
    }, () => ({ hierarchy: [{ name: "Text" }], frame: { left: 150, top: 400, width: 100, height: 20 }, closestInstance: text }));
    // On screen the text is at y = 460..480 (the sheet starts 60 down).
    const result = await inspectAt(global, 0.5, 470 / 800);
    expect(asked[0]).toEqual([200, 410]);
    expect(result.frame).toEqual({ x: 150, y: 460, width: 100, height: 20 });
  });

  it("finds nothing in the dimmed screen above a page sheet", async () => {
    const { global, asked } = app((root) => {
      const sheet = host("RNSModalScreen", box(0, 0, 400, 740));
      link(root, sheet);
    });
    const result = await inspectAt(global, 0.5, 30 / 800);
    expect(asked).toEqual([]);
    expect(result.items).toEqual([]);
  });
});

describe("native presentations", () => {
  function withAlert() {
    const calls: any[][] = [];
    const Alert = { alert: (...args: any[]) => calls.push(args) };
    const modules = new Map<number, any>([[7, { verboseName: "node_modules/react-native/Libraries/Alert/Alert.js", isInitialized: false }]]);
    const metro: any = (id: number) => {
      modules.get(id)!.isInitialized = true;
      modules.get(id)!.publicModule = { exports: { default: Alert } };
      return { default: Alert };
    };
    metro.getModules = () => modules;
    return { global: { __r: metro } as any, Alert, calls };
  }

  it("loads Alert when nothing did yet, wraps it once and keeps calling it", () => {
    const { global, Alert, calls } = withAlert();
    expect(wrapPresenters(global)).toBe(1);
    const wrapped = Alert.alert;
    expect(wrapPresenters(global)).toBe(1);
    expect(Alert.alert).toBe(wrapped);
    Alert.alert("Delete download?", "It cannot be undone.", [{ text: "Cancel" }, { text: "Delete" }]);
    expect(calls).toHaveLength(1);
    expect(presentations(global)[0]).toMatchObject({ kind: "Alert.alert", texts: ["Delete download?", "It cannot be undone.", "Cancel", "Delete"] });
    expect(presentations(global)[0].stack).toContain("Error");
  });

  it("keeps each wrapped call on its own original", () => {
    const { global, Alert, calls } = withAlert();
    const prompts: any[][] = [];
    (Alert as any).prompt = (...args: any[]) => prompts.push(args);
    wrapPresenters(global);
    Alert.alert("A");
    (Alert as any).prompt("P");
    expect(calls.map((c) => c[0])).toEqual(["A"]);
    expect(prompts.map((c) => c[0])).toEqual(["P"]);
    expect(presentations(global).map((p) => p.kind)).toEqual(["Alert.alert", "Alert.prompt"]);
  });

  it("records the app's call, not the one Alert.alert makes inside it", () => {
    const { global, Alert } = withAlert();
    (Alert as any).prompt = () => {};
    (Alert as any).alert = (...args: any[]) => (Alert as any).prompt(...args);
    wrapPresenters(global);
    Alert.alert("Delete?");
    expect(presentations(global).map((p) => p.kind)).toEqual(["Alert.alert"]);
  });

  it("recognises the alert on screen by its texts, the newest first", () => {
    const { global, Alert } = withAlert();
    wrapPresenters(global);
    Alert.alert("First");
    Alert.alert("Second", undefined, [{ text: "OK" }]);
    expect(presentationShowing(global, ["Second", "OK"])?.texts[0]).toBe("Second");
    expect(presentationShowing(global, ["First"])?.texts[0]).toBe("First");
    expect(presentationShowing(global, ["Something else"])).toBeNull();
  });

  const element = { x: 0.5, y: 0.5, width: 0.3, height: 0.05, label: "OK" };

  it("says an element is React when a React view with its frame and text is there", async () => {
    const button = host("RCTView", box(120, 400, 120, 40));
    link(button, fiber({ tag: 6, memoizedProps: "OK" }));
    const { global } = app((root) => link(root, button));
    const result = await nativeAt(global, { labels: ["OK"], element: { ...element, x: 0.3 } });
    expect(result).toMatchObject({ modal: false, react: true });
  });

  it("does not take a native header button for the React row behind it", async () => {
    const row = host("RCTView", box(120, 400, 120, 40));
    link(row, fiber({ tag: 6, memoizedProps: "Add preset" }));
    const { global } = app((root) => link(root, row));
    const result = await nativeAt(global, { labels: ["Back", "OK"], element: { ...element, x: 0.3, label: "Back" } });
    expect(result).toEqual({ modal: false, react: false, items: [] });
  });

  it("makes an alert the app opened modal, wherever the pointer is", async () => {
    // A settings row behind the alert's "Pangolin" button, nearly the same rectangle.
    const row = host("RCTView", box(20, 408, 354, 46));
    link(row, fiber({ tag: 6, memoizedProps: "Add preset" }));
    const { global } = app((root) => link(root, row));
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.alert", texts: ["Choose a preset", "Pangolin", "Cancel"], stack: "Error\n    at addPreset (http://localhost:8081/index.bundle:10:5)" }];
    const result = await nativeAt(global, { labels: ["Choose a preset", "Pangolin", "Cancel"], element: { x: 0.142, y: 0.515, width: 0.716, height: 0.055, label: "Pangolin" } });
    expect(result.modal).toBe(true);
    expect(result.items).toEqual([{ name: 'Alert.alert("Choose a preset")', host: false, stack: expect.stringContaining("index.bundle:10:5") }]);
  });

  it("forgets an alert once it is dismissed, though one of its texts is still on screen", async () => {
    const { global } = app(() => {});
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.alert", texts: ["Choose a preset", "Pangolin", "Cancel"], stack: "" }];
    expect(presentationShowing(global, ["Cancel", "Save"])).toBeNull();
    expect((await nativeAt(global, { labels: ["Cancel", "Save"] })).modal).toBe(false);
  });

  it("makes an open native menu modal and names the React component declaring the nearest one", async () => {
    const owner = fiber({ tag: 0, type: { displayName: "MediaOptions" } });
    const { global } = app((root) => {
      const far = host("ViewManagerAdapter_ExpoUI_MenuView", box(10, 10, 40, 40));
      // As Expo UI names it, a nested menu with no height.
      const near = host("ViewManagerAdapter_ExpoUI_MenuView_1", box(330, 420, 48, 0), {}, { _debugOwner: owner } as any);
      link(root, far, near);
    });
    const result = await nativeAt(global, {
      labels: ["Quality: Auto", "Dismiss context menu"],
      menu: { x: 0.3, y: 0.45, width: 0.6, height: 0.1, backdrop: { x: 0, y: 0, width: 1, height: 1, label: "Dismiss context menu" } },
    });
    expect(result.modal).toBe(true);
    expect(result.items.map((i) => i.name)).toEqual(["ViewManagerAdapter_ExpoUI_MenuView_1", "MediaOptions"]);
  });

  it("does not take a React sheet's backdrop for a native menu", async () => {
    const owner = fiber({ tag: 0, type: { displayName: "MediaOptions" } });
    const sheetText = host("RCTText", box(100, 640, 200, 20));
    link(sheetText, fiber({ tag: 6, memoizedProps: "New group" }));
    const { global } = app((root) => {
      // @gorhom/bottom-sheet's backdrop: a full-screen pressable labelled for VoiceOver.
      const backdrop = host("RCTView", box(0, 0, 400, 800), { accessibilityLabel: "Bottom sheet backdrop" });
      const menuHost = host("ViewManagerAdapter_ExpoUI_MenuView_1", box(330, 600, 48, 0), {}, { _debugOwner: owner } as any);
      link(root, menuHost, backdrop, sheetText);
    });
    const result = await nativeAt(global, {
      labels: ["Bottom sheet backdrop", "New group"],
      menu: { x: 0, y: 0.6, width: 1, height: 0.4, backdrop: { x: 0, y: 0, width: 1, height: 1, label: "Bottom sheet backdrop" } },
      element: { x: 0.25, y: 0.8, width: 0.5, height: 0.025, label: "New group" },
    });
    expect(result).toMatchObject({ modal: false, react: true, menu: false });
  });

  it("forgets an alert whose button was pressed", () => {
    const { global, Alert, calls } = withAlert();
    wrapPresenters(global);
    let pressed = 0;
    Alert.alert("Delete?", undefined, [{ text: "Delete", onPress: () => pressed++ }]);
    expect(presentationShowing(global, ["Delete?", "Delete"])).not.toBeNull();
    calls[0][2][0].onPress();
    expect(pressed).toBe(1);
    expect(presentationShowing(global, ["Delete?", "Delete"])).toBeNull();
  });

  it("forgets an alert without buttons once its default OK is pressed", () => {
    const { global, Alert, calls } = withAlert();
    wrapPresenters(global);
    Alert.alert("Saved");
    // One button without text: iOS draws its own OK for it, and calls it back as key 0.
    expect(calls[0][2]).toHaveLength(1);
    expect(calls[0][2][0].text).toBeUndefined();
    expect(presentationShowing(global, ["Saved", "OK"])).not.toBeNull();
    calls[0][2][0].onPress();
    // A sparse screen that shows the same text and one other label.
    expect(presentationShowing(global, ["Saved", "Done"])).toBeNull();
  });

  it("adds iOS's default OK to an empty button list on iOS only: Android shows none", () => {
    const ios = withAlert();
    ios.global.__DOCKSIDE_IOS__ = true;
    wrapPresenters(ios.global);
    ios.Alert.alert("Saved", undefined, []);
    expect(ios.calls[0][2]).toHaveLength(1);
    ios.calls[0][2][0].onPress();
    expect(presentations(ios.global)[0].dismissed).toBe(true);

    const android = withAlert();
    android.global.__DOCKSIDE_IOS__ = false;
    wrapPresenters(android.global);
    android.Alert.alert("Saved", undefined, []);
    expect(android.calls[0][2]).toEqual([]);
  });

  it("forgets a cancelable alert closed outside its buttons", () => {
    const { global, Alert, calls } = withAlert();
    wrapPresenters(global);
    let dismissed = 0;
    Alert.alert("Saved", undefined, [{ text: "OK" }], { cancelable: true, onDismiss: () => dismissed++ });
    calls[0][3].onDismiss();
    expect(dismissed).toBe(1);
    expect(calls[0][3].cancelable).toBe(true);
    expect(presentations(global)[0].dismissed).toBe(true);
  });

  it("forgets an alert the native tree stopped showing, even closed by a button it could not wrap", () => {
    const { global } = app(() => {});
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.prompt", texts: ["Name"], stack: "", extra: 2 }];
    expect(presentationShowing(global, ["Name", "OK", "Cancel"])).not.toBeNull();
    // No read: nothing is known.
    expect(presentationShowing(global, [])).toBeNull();
    expect(presentations(global)[0].dismissed).toBeUndefined();
    // Closed: the screen behind it.
    expect(presentationShowing(global, ["Home", "Back", "Play"])).toBeNull();
    expect(presentationShowing(global, ["Name", "OK", "Cancel"])).toBeNull();
  });

  it("knows a prompt without buttons by the two buttons iOS adds, whatever their language", () => {
    const { global } = withAlert();
    const prompts: any[][] = [];
    (global.__r(7).default as any).prompt = (...args: any[]) => prompts.push(args);
    wrapPresenters(global);
    (global.__r(7).default as any).prompt("Rename", "A new name");
    expect(presentationShowing(global, ["Rename", "A new name", "Valider", "Annuler"])).not.toBeNull();
    // A third label is a screen, not the prompt.
    expect(presentationShowing(global, ["Rename", "A new name", "Valider", "Annuler", "Library"])).toBeNull();
    // Type "default" gets OK alone, as does an alert.
    (global.__r(7).default as any).prompt("Done", undefined, undefined, "default");
    expect(presentationShowing(global, ["Done", "OK", "Cancel"])).toBeNull();
    expect(presentationShowing(global, ["Done", "OK"])).not.toBeNull();
  });

  it("keeps an alert's allowance at one label: two more is a screen", () => {
    const { global } = app(() => {});
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.alert", texts: ["Video"], stack: "", extra: 1 }];
    expect(presentationShowing(global, ["Video", "OK"])).not.toBeNull();
    expect(presentationShowing(global, ["Video", "Back", "Play"])).toBeNull();
  });

  it("does not forget an alert it never saw", () => {
    const { global } = app(() => {});
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.alert", texts: ["Later"], stack: "" }];
    expect(presentationShowing(global, ["Home", "Back", "Play"])).toBeNull();
    expect(presentationShowing(global, ["Later", "OK"])).not.toBeNull();
  });

  it("does not take a screen showing an alert's only text for the alert", () => {
    const { global } = app(() => {});
    global.__DOCKSIDE_PRESENTATIONS__ = [{ kind: "Alert.alert", texts: ["Video"], stack: "" }];
    // Up, iOS lists the title and its default button only.
    expect(presentationShowing(global, ["Video", "OK"])).not.toBeNull();
    // Dismissed, a "Video" heading on a screen full of other labels.
    expect(presentationShowing(global, ["Video", "Overview", "Back", "Play"])).toBeNull();
  });

  it("searches the tree of the root it measured, not an older one still registered", async () => {
    const { global } = app((root) => {
      const backdrop = host("RCTView", box(0, 0, 400, 800), { accessibilityLabel: "Bottom sheet backdrop" });
      link(root, backdrop);
    });
    const hook = global.__REACT_DEVTOOLS_GLOBAL_HOOK__;
    const live = hook.getFiberRoots();
    // A smaller root registered first, from an earlier mount.
    const oldView: any = box(0, 0, 400, 60);
    const oldHost = host("RCTView", oldView);
    oldView.__internalInstanceHandle = oldHost;
    const oldRoot = fiber({ tag: 3 });
    link(oldRoot, oldHost);
    hook.getFiberRoots = () => new Set([{ current: oldRoot }, ...live]);
    const result = await nativeAt(global, {
      labels: ["Bottom sheet backdrop"],
      menu: { x: 0, y: 0.6, width: 1, height: 0.4, backdrop: { x: 0, y: 0, width: 1, height: 1, label: "Bottom sheet backdrop" } },
    });
    expect(result.modal).toBe(false);
  });

  it("does not take a text behind a translucent native tab for the tab", async () => {
    const text = host("RCTText", box(130, 740, 60, 16));
    link(text, fiber({ tag: 6, memoizedProps: "Next up" }));
    const { global } = app((root) => link(root, text));
    const tab = { x: 0.288, y: 0.91, width: 0.25, height: 0.062, label: "Library" };
    const result = await nativeAt(global, { labels: ["Library"], element: tab, inside: idOf(text as any) });
    expect(result).toMatchObject({ modal: false, react: false });
    // The same text inside an element it labels is that element.
    const labelled = await nativeAt(global, { labels: ["Next up"], element: { ...tab, label: "Next up" }, inside: idOf(text as any) });
    expect(labelled.react).toBe(true);
  });

  it("looks at menus only while one is open", async () => {
    const { global } = app((root) => link(root, host("ViewManagerAdapter_ExpoUI_MenuView_1", box(330, 420, 48, 0))));
    const result = await nativeAt(global, { labels: ["Library"], element: { ...element, label: "Library" } });
    expect(result).toEqual({ modal: false, react: false, items: [] });
  });

  it("matches a React view by its label, and an icon by its frame alone", () => {
    const card = host("RCTView", box(0, 0, 10, 10));
    link(card, fiber({ tag: 6, memoizedProps: "Parasite" }), fiber({ tag: 6, memoizedProps: 2019 }));
    expect(saysLabel(card, "Parasite, 2019")).toBe(true);
    expect(saysLabel(card, "Pangolin")).toBe(false);
    expect(saysLabel(host("RCTView", box(0, 0, 10, 10), { accessibilityLabel: "Media options" }), "Media options")).toBe(true);
    expect(saysLabel(host("RCTView", box(0, 0, 10, 10)), "Arrow Down Circle")).toBe(true);
    const icon = host("RCTText", box(0, 0, 10, 10));
    link(icon, fiber({ tag: 6, memoizedProps: "\uf10e" }));
    expect(saysLabel(icon, "Arrow Down Circle")).toBe(true);
  });
});
