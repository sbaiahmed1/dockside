# Element inspector

**Phase:** P2 · **Status:** done

## Goal

In VS Code, the user turns on Inspect on the device view, points at the device screen to see the element under
the pointer outlined, and clicks to open the JSX line that created it. A right-click lists the whole hierarchy
under the point (host view up to the screen component), each entry opening its own source. The other way round,
moving the editor cursor into a JSX tag selects the element it created on the device (outlined, selected in
Components and Styles), the same as **Follow Editor Cursor** in the JetBrains plugin. Behaviour matches the
JetBrains plugin; only the PSI lookups (the JSX tag under the caret, opening a file at a line) become TypeScript
compiler API and VS Code editor calls in the extension.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/inspector/InspectorService.kt` (inspect mode, `inspectAt`,
  `location` (JSX `source` for React 18, creation stack symbolicated for React 19), `open`, `StackParsing`,
  `NormalizedRect`, `Inspection.primary`)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/inspector/ElementLocator.kt` (`elementsAt(file, line, column)`
  through `elementSites`, `CaretListener` on every editor, `XmlTag` under the caret through `PsiTreeUtil`,
  `ignoreNextNavigation`, status text "rendered N times", `ancestorAmong` to keep a selection made on the device,
  persisted `dockside.followEditorCursor`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (Inspect toggle, hover highlight, click opens the
  primary component, right-click `showHierarchy`, status "No source location for …"; the hovered element also
  feeds `LayoutOverlayService.hovered`), `plugin/src/main/kotlin/dev/dockside/ui/StylePanel.kt` (Follow Editor
  Cursor toggle and its status line)
- runtime-js: `runtime-js/src/inspector.ts` (`inspectAt`: `viewDataAt`, `describeChain`, root measuring),
  `runtime-js/src/tree.ts` (`elementSites`, `ancestorAmong`, `componentFrame`), `runtime-js/src/fiber.ts`
  (`creationSite`, `displayName`)
- MCP: `rn_inspect_at` and `rn_inspect_mode` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`
  (set `InspectorService.shown` to outline what an agent inspected)
- Tests: `runtime-js/test/inspector.test.ts`, `plugin/src/test/kotlin/dev/dockside/runtime/AppRuntimeIntegrationTest.kt`

## Core work

`InspectorService` moves to `core` almost as is: `@Service`/`Project` becomes `DocksideContext`,
`RuntimeBridge` and the symbolicator are already pure. `open()` is split: the core part returns the
`StackFrame`; navigation stays in each IDE (JetBrains: `OpenFileDescriptor`; VS Code: `window.showTextDocument`).
`StackParsing` and `NormalizedRect` move to `core` unchanged.

`ElementLocator.elementsAt` (site list, one symbolication batch, match on canonical file and line, sort by column
distance then host) moves to `core`. The caret listener and the `XmlTag` lookup stay IDE-side: in VS Code the
extension finds the JSX opening element under the selection with the TS compiler API
(see [editor-integration.md](../foundations/editor-integration.md)) and sends its file, line and column. The
"keep a selection made on the device" rule (`ancestorAmong`) and the status text move to `core` so both IDEs say
the same thing.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `inspector.setMode` | request | `{ on: boolean }` → `{ on }` |
| `inspector.inspectAt` | request | `{ x: number, y: number }` (fractions of the screen) → `{ highlight: NormalizedRect \| null, components: [{ id?: number, name, host: boolean, location?: { file, line, column } }], primary?: number, native?: boolean }` (`primary`: index into `components`; `native`: see below) |
| `inspector.hover` | request | `{ x, y } \| null` → `{ highlight: NormalizedRect \| null }` (cheap path while the pointer moves; also sets the layout overlay focus) |
| `inspector.locateJsx` | request | `{ file, line, column, tagName }` (1-based line, 0-based column of `<`) → `{ elements: [{ id, name, host }], selected?: number, status?: string }`; selects the element in Styles/Components as `ElementLocator.onCaret` does |
| `inspector/mode` | event | `{ on: boolean }` (also raised by the `rn_inspect_mode` MCP tool) |
| `inspector/shown` | event | `{ rect: NormalizedRect \| null }` (an agent's `rn_inspect_at`, drawn while Inspect is on) |
| `inspector/followStatus` | event | `{ text: string \| null }` ("<View> · rendered 3 times, showing the first …", "<Text> (home.tsx:12) is not on the device's screen, which shows /explore") |

`NormalizedRect` is `{ x, y, width, height }` in fractions of the app's root view, as in `InspectorService.kt`.

### Native UI and sheets

Some of what the user points at has no React view, or is not where Fabric thinks it is:

- **Native UI over the app**: an `Alert.alert`, an action sheet, a native menu (Expo UI, `@react-native-menu/menu`,
  context menus), navigation chrome (native-stack header buttons, native tabs). `InspectorService.inspectAt` reads
  the native accessibility tree (`NativeAccessibility.read`, cached 300 ms on a click and 1.5 s while hovering)
  and the runtime's `nativeAt` (`runtime-js/src/presentations.ts`) decides:
  - **A modal is up** (an alert the app opened, all its texts on screen; or a native menu, recognised by the
    full-screen layer that dismisses it, unless a React view such as a bottom sheet's backdrop is that layer):
    it alone is inspected, as VoiceOver reads it alone. The result has `native: true`: the native element under
    the pointer (`Native Button "OK"`), or outside it the modal as a whole (`Native alert`, `Native menu`), then
    what opened it: the `Alert.alert` / `Alert.prompt` / `ActionSheetIOS.showActionSheetWithOptions` call at its
    call site (the runtime wraps those calls), or the component declaring the native menu nearest the popup.
  - **Otherwise** the smallest native element under the point (`NativeOverlay.elementAt`) is checked against the
    React answer: it stands when its view lies within that element, or when a shown React view has about the same
    frame and, if it has any text or accessibility label, the same one. If not, the element is native chrome:
    `native: true` with no opener.
  - **Not covered**: sheets drawn by another process (the share sheet, Apple Pay). The native tree lists their
    elements, but in the remote view's own coordinates. Android: the native tree is not read there yet (its
    dump takes about a second); dialogs and menus on Android are still inspected as the React view behind them.
- **Sheets presented by iOS** (`presentation: "modal"` / `"formSheet"`, `<Modal presentationStyle="pageSheet">`):
  Fabric lays their content out from (0, 0), but iOS shows a page sheet lower and a form sheet centred on an
  iPad. `inspectAt` in `runtime-js/src/inspector.ts` moves the point into the topmost sheet's coordinates and the
  outline back (`presentedOffset`); the dimmed screen above a page sheet picks nothing. Verified with a page sheet on an
  iPhone; form sheets on an iPad and RN `<Modal>` follow the same rule but are untested.

## VS Code surface

- Device view (webview, [run-debug/device.md](../run-debug/device.md)): Inspect toggle button; while on, pointer
  move calls `inspector.hover` (throttled to one call in flight), click calls `inspector.inspectAt` and opens
  `primary`, right-click shows a hierarchy menu inside the webview (one row per component, host views greyed,
  "no source" rows disabled). Overlay drawn on a canvas over the frame (see
  [webview-ui.md](../foundations/webview-ui.md)).
- Commands: `dockside.inspect.toggle` (keybinding suggestion `ctrl+alt+i` / `cmd+alt+i` when the device view is
  focused), `dockside.inspect.followEditorCursor.toggle`.
- Setting: `dockside.inspector.followEditorCursor` (boolean, default `true`), replacing the
  `PropertiesComponent` key `dockside.followEditorCursor` ([settings.md](../foundations/settings.md)).
- Editor APIs: `window.onDidChangeTextEditorSelection` (replaces `CaretListener`), TS compiler API JSX lookup
  (replaces `PsiTreeUtil.getParentOfType(…, XmlTag)`), `window.showTextDocument` + `TextEditor.revealRange`
  (replaces `OpenFileDescriptor.navigate`). The follow status shows in the Styles view header and as a status bar
  text while the cursor is in a JSX file.

## Sub-features

- [x] **Inspect mode toggle**: pointer inspects instead of touching the device; off clears the outline.
  - core: `InspectorService.mode`/`setMode` in `core`; turning off clears `shown`.
  - protocol: `inspector.setMode`, `inspector/mode` event (the MCP tool `rn_inspect_mode` flips it too).
  - extension: toggle button in the device view toolbar, `dockside.inspect.toggle` command, cursor changes to a
    crosshair; touch input suppressed while on.
  - test: contract test that `setMode(false)` emits `inspector/mode {on:false}` and `inspector/shown {rect:null}`;
    webview unit test that clicks are not sent as touches while on.
  - done: `inspector.setMode`/`getState`, `inspector/mode` event (also when `rn_inspect_mode` flips it). Inspect button in the app toolbar (checked while on), `dockside.inspect.toggle [on]` with ⌘⌥I / Ctrl+Alt+I when the side bar view has focus, context key `dockside.inspecting`. While on the canvas has a crosshair and no touch reaches the device; works on a view-only iPhone too. Daemon test: mode events and a point off the screen refused.
- [x] **Hover outline**: the element under the pointer is outlined live.
  - core: `inspectAt` returning only `highlight`; also sets `LayoutOverlayService.hovered`.
  - protocol: `inspector.hover`.
  - extension: throttle (drop moves while a call is pending), draw the rect on the overlay canvas, scaled to the
    displayed frame (rotation and device bezel aware, same transform as touches).
  - test: `runtime-js/test/inspector.test.ts` stays the runtime oracle; extension e2e moves the pointer over a
    known `Text` of `examples/expo-app` and checks a rect is drawn.
  - done: `inspector.hover` (one call in flight, the latest move sent after it: `Latest` in `webview/device/inspect.ts`), outline drawn as a positioned box over the displayed screen; it also sets `LayoutOverlayService.hovered`. Rotation is not applied to the outline, as in the plugin (`toDisplayed` is the identity there).
- [x] **Click opens the source**: the closest user component with a location opens at its JSX line.
  - core: `Inspection.primary`, `location()` with React 18 `source` and React 19 stack symbolication through Metro.
  - protocol: `inspector.inspectAt` result carries `location` per component and `primary`.
  - extension: `showTextDocument(Uri.file(file), { selection: new Range(line-1, column, line-1, column) })`; before
    that, tell the follow-cursor handler to ignore the next selection change for 1.5 s (port of
    `ignoreNextNavigation`); no location → status bar message "No source location for <name>".
  - test: e2e on the iOS simulator and the Android emulator: click the "Explore" title, assert the active editor
    is `examples/expo-app/src/app/explore.tsx` at the JSX line.
  - done: `inspector.inspectAt {select: true}` selects the native view in Styles and reveals the component, then `inspector.open` opens the primary through core's `InspectorService.open` (which sets the 1.5 s ignore window and asks the extension's `editor.openLocation`). A pick ends Inspect; the status line says "No source location for …" or "No React component found there…".
- [x] **Hierarchy on right-click**: every component under the point, each opening its own location.
  - core: none beyond `inspectAt` (`describeChain`).
  - protocol: same result as above.
  - extension: webview context menu listing `components`; selecting a host view selects it in Styles
    (`style.select`), a component opens it.
  - test: webview unit test on a recorded `inspectAt` payload; manual check on both platforms.
  - done: `HierarchyMenu.tsx`, a menu at the pointer listing the plugin's rows (components, and host views with a location), file:line on the right, host views greyed, the primary in bold, rows without a location disabled; Escape or a click outside closes it. Unit tested on a recorded result (`test/unit/inspector.test.ts`).
- [x] **Follow editor cursor**: the JSX tag under the caret selects its element on the device.
  - core: `elementsAt` + selection rules (keep a device pick inside the tag via `ancestorAmong`, else first
    match; clear Styles and the highlight when nothing on screen comes from the tag) + status text.
  - protocol: `inspector.locateJsx`, `inspector/followStatus`.
  - extension: `onDidChangeTextEditorSelection` for `.js/.jsx/.ts/.tsx`, only when the runtime is connected and
    the setting is on; find the innermost `JsxElement`/`JsxSelfClosingElement` containing the offset with the TS
    compiler API, key on file:line:column of `<` to skip repeats, debounce 250 ms, cancel the previous request.
  - test: extension unit test of the JSX lookup on fixtures (nested tags, fragments, self-closing, `.js` files
    with JSX); e2e: put the cursor in a `<Text>` of `src/app/index.tsx`, assert Styles shows it and the device
    outline is drawn.
  - done: `src/inspector/jsx.ts` finds the innermost `JsxElement`/`JsxSelfClosingElement` with the bundled TypeScript package (loaded at the first cursor move in a JS/TS file, parse cached per text), skipping fragments; `InspectorControl` sends `inspector.locateJsx` once per tag (core debounces 250 ms and selects as `ElementLocator.tagAtCursor`). Setting `dockside.inspector.followEditorCursor` (default on) is sent with `inspector.setFollow`; the follow status shows in the status bar (click: stop following). The selected element's outline comes as `inspector/highlight` (ComponentTreeService's highlight) and is drawn while Inspect is off.
- [x] **Agent-shown element**: an outline set by `rn_inspect_at` while Inspect is on.
  - core: `InspectorService.shown`.
  - protocol: `inspector/shown`.
  - extension: device view draws it like the hover outline.
  - test: contract test calling the MCP tool through the daemon's endpoint and expecting the event.
  - done: `inspector/shown`, drawn while Inspect is on when no hover outline is there. Checked by hand only (acceptance 6).

## Settled during the work

- Core already had `InspectorService` and `ElementLocator` (moved with core extraction); the daemon only adds the
  `inspector` domain. `inspector.locateJsx` answers at once: the selection and the status come later as events,
  because core debounces and cancels (the table above said it returned the elements).
- Events start from the value held when the domain starts, not `drop(1)`: a `setMode` sent right after the hello
  answer came before the collector, and its event was the one dropped.
- The TypeScript package is bundled in `extension.js` (about 9 MB unminified) and loaded only at the first cursor
  move in a JS or TS file.
- **Runtime fix, shared with the plugin:** Fabric's `getInspectorDataForViewAtPoint` finds views of screens that are
  mounted but not shown (an inactive JS tab: `RNSScreen` with `activityState: 0`). After visiting the Shop tab,
  inspecting the Home title found the shop's price. `runtime-js/src/inspector.ts` now checks the hit; inside a hidden
  screen it hit-tests again in JavaScript (`shownHostAt`): hidden screens and LogBox skipped, `pointerEvents`
  followed (React Native's full-screen `DebuggingOverlay` is `none`), the last view drawn under the point wins.
- **Same for Follow Editor Cursor:** `elementSites` (runtime `tree.ts`) listed elements of hidden tabs too, so a tag
  of a tab visited earlier was "found" and selected while the device showed another screen. It now skips inactive
  screens and LogBox, and the status says the tag is not on the device's screen.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`inspector/`, `runtime/`, symbolicator)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md)
- [foundations/webview-ui.md](../foundations/webview-ui.md) (overlay canvas, context menus in webviews)
- [foundations/editor-integration.md](../foundations/editor-integration.md) (JSX element at offset)
- [foundations/settings.md](../foundations/settings.md)
- [run-debug/device.md](../run-debug/device.md) (device view, coordinate transform), [run-debug/run.md](../run-debug/run.md)
- Shared with [components-tree.md](components-tree.md) and [styles.md](styles.md) (selection and highlight)

## Acceptance

On `examples/expo-app`, run on the iOS simulator, then on the Android emulator:

1. Turn on Inspect. Move over the home screen: the outline follows the pointer.
2. Click a title: `src/app/index.tsx` opens at the JSX line of that title; the Styles selection does not jump
   because of that navigation.
3. Right-click a button: the menu lists the host view, the button component and the screen; each entry opens
   its line.
4. Turn Inspect off: touches reach the app again.
5. In `src/app/index.tsx`, move the cursor into a `<Text>` tag: the element is outlined on the device and shown
   in Styles. Put it in a tag of another screen: the status says it is not on the device's screen.
6. From a terminal agent, call `rn_inspect_mode` then `rn_inspect_at`: the device view shows the outline.

## Acceptance results

- iOS (iPhone 17) and Android (Medium_Phone_API_37.0): the integration check *follows the editor cursor to the
  element on the device, inspects it and opens its code* passes on both. After the router check has visited every
  tab, the cursor in the home title's tag outlines it (5); Inspect at its centre outlines it, lists `ThemedText` at
  `index.tsx:39` among 19 components and opens that line (1, 2), with no new selection from the cursor move;
  Inspect off (4); a tag of `explore.tsx` gives "… is not on the device's screen, which shows /" (5).
- By hand on iPhone 17 in VS Code 1.149: the Inspect button, its hint, a click on the title opening the primary
  (`themed-text.tsx:14`, the `Text` that `ThemedText` creates: the closest user component with a location, core's
  rule, as in the plugin) and Inspect turning off.
- Not yet checked by hand: the right-click menu (3; argent cannot right-click a webview, the rows are unit tested),
  the hover outline while moving, and an agent's outline (6).

## Gaps, risks, open questions

- React 19 creation stacks need Metro symbolication for each pick; latency must stay under ~150 ms for hover.
  Hover uses `highlight` only and never symbolicates.
- `onDidChangeTextEditorSelection` fires for programmatic selections too; the 1.5 s ignore window is a heuristic,
  as in JetBrains. A better signal (`TextEditorSelectionChangeKind.Command`) may be enough: to verify.
- The TS compiler API parse of a large file on every cursor move: reuse the cached `SourceFile` from
  editor-integration and only reparse on document version change.
- Webview right-click menus are custom HTML (VS Code's `webview/context` menu contribution could be used
  instead; to decide in webview-ui.md).
