# Styles

**Phase:** P2 · **Status:** done

## Goal

A Styles view lists the elements on screen as a searchable tree and shows the selected element's computed
style as a Property / Value table with its box model diagram (margin, border, padding, size, flex direction,
justify, align, gap). Values are edited live on the device, properties can be added, the app's own style put
back with Reset, and **Write to Code** writes the changed properties into the JSX that creates the element: the
inline style object, the `StyleSheet.create` entry it references, the last object of a style array, or a new
`style={{ … }}` attribute. A Layout overlay on the device view outlines every view and paints the margin and
padding of the focused one. Same as the JetBrains Styles tab; the PSI edit becomes a TS compiler API analysis
plus a `WorkspaceEdit` in the extension.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/style/StyleService.kt` (`target`/`select`, `get` → `Styles`
  (`hostId`, `element`, `style`, `overrides`, `owner`, `site`), `set` (null = app's value again), `location`,
  `writeToCode` with `WriteCommandAction` on the `XmlTag` from `AuditIssueAnnotator.tagAt`, `edit` (inline
  `JSObjectLiteralExpression`, `JSArrayLiteralExpression` last object, `JSReferenceExpression` →
  `styleSheetEntry` through `JSVariable` → `JSCallExpression` → `findProperty`; otherwise insert
  `style={…}`, append to an array, or wrap an expression in `[expr, {…}]`), `setProperties` (replace, remove
  with comma, insert after the last property), `jsValue`)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/overlay/LayoutOverlayService.kt` (`Edges`, `FlexLayout`,
  `BoxModel`, `LayoutBox`, `LayoutOverlay`, `setEnabled` polling, focus = hovered else Styles target, `boxModel`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/StylePanel.kt` (actions Pick on Device, Follow Editor Cursor,
  Refresh Elements, Add Property, Reset, Write to Code; element tree with speed search; "That element is gone
  (the screen changed). Pick it again."; "Written to file:line (inline style)"),
  `plugin/src/main/kotlin/dev/dockside/ui/BoxModelView.kt` (diagram + tooltip),
  `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (Layout overlay toggle),
  `plugin/src/main/kotlin/dev/dockside/ui/OverlayPainters.kt`
- runtime-js: `runtime-js/src/style.ts` (`styleGet`, `styleSet`, `parseStyleValue`), `runtime-js/src/overlays.ts`
  (`layoutOverlay`, `boxModel`, `edges`), `runtime-js/src/tree.ts` (element tree shared with Components)
- Tests: `plugin/src/test/kotlin/dev/dockside/overlay/OverlaysTest.kt`, `runtime-js/test/overlays.test.ts`,
  `plugin/src/test/kotlin/dev/dockside/features/PluginFeaturesIntegrationTest.kt`

## Core work

The device side of `StyleService` (`select`, `get`, `set`, `location`, `jsValue`) and the whole of
`LayoutOverlayService` move to `core`. `writeToCode`/`edit`/`styleSheetEntry`/`setProperties` stay in the
JetBrains plugin (PSI); the VS Code extension reimplements them on the TS compiler API in its editor-integration
layer. To keep both IDEs producing the same text, the decision logic is written down as a shared fixture set
(input file, line, changes → expected output and "what" label) run by the Kotlin test suite and by the extension's
unit tests.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `style.select` | request | `{ id: number \| null }` → `{}` |
| `style.get` | request | `{ id: number }` → `{ hostId, element, style: Record<string, Json>, overrides: Record<string, Json>, owner?: string, location?: { file, line, column } } \| null` |
| `style.set` | request | `{ id: number, prop: string, value: string \| null }` → `{ applied: boolean }` |
| `style.jsValue` | request | `{ text: string }` → `{ source: string }` (optional; the extension may port `jsValue` instead) |
| `style/target` | event | `{ id: number \| null, reason?: string }` (reason: "The device's screen changed: choose an element again.") |
| `layout.setEnabled` | request | `{ on: boolean }` → `{}` |
| `layout.boxModel` | request | `{ id: number }` → `BoxModel \| null` |
| `layout/overlay` | event | `{ boxes: [{ id, rect: NormalizedRect, depth }], focus: BoxModel \| null } \| null` |

`BoxModel` mirrors `LayoutOverlayService.BoxModel`: frame in points and as screen fractions, `margin`,
`border`, `padding` as `Edges { top?, right?, bottom?, left? }`, and `flex?: { direction, justify, align,
mainGap? }`.

## VS Code surface

- Webview view `dockside.styles`: element tree (top), header with owner · element and the follow status, box
  model diagram (SVG), Property / Value table with inline editing.
- View title actions / commands: `dockside.style.pick` (turns on Inspect and focuses the device view),
  `dockside.inspect.followEditorCursor.toggle`, `dockside.style.refresh`, `dockside.style.addProperty`
  (two `window.showInputBox` prompts, as the two Swing dialogs), `dockside.style.reset`,
  `dockside.style.writeToCode`.
- Device view toggle and command `dockside.layoutOverlay.toggle`.
- Editor APIs ([editor-integration.md](../foundations/editor-integration.md)): TS compiler API to find the JSX
  element starting on the location line (port of `AuditIssueAnnotator.tagAt`) and its `style` attribute;
  `program.getTypeChecker()` or a same-file declaration walk to resolve `styles.card` to the
  `StyleSheet.create({...})` property; edits collected end-to-start into one `WorkspaceEdit`, applied with
  `workspace.applyEdit`, then `document.save()` so Metro's Fast Refresh picks it up (the JetBrains version saves
  the document too). One edit = one undo step.

## Sub-features

- [x] **Element tree**: elements on screen, search, selection outlines on device.
  - done: the Components tree list reused (`TreeList`), watched as owner `panel-styles`; selecting calls `components.select` (outline + Styles); type in the search field to filter.
  - core: reuses `ComponentTreeService` (watched while the view is visible).
  - protocol: `components.watch`, `components/tree`, `components.highlight`, `style.select`.
  - extension: tree in the Styles webview with type-to-filter; selection sends `style.select` + highlight.
  - test: webview unit test on a recorded tree.
- [x] **Pick on Device**: Inspect a host element and show its style.
  - done: the toolbar turns Inspect on; a pick selects the host view under the point (`inspector.inspectAt` with `select`).
  - core: device pick selects the first host component with an id (as `DevicePanel`).
  - protocol: `inspector.setMode`, `style/target`.
  - extension: command focuses the device view and turns on Inspect.
  - test: e2e on both platforms.
- [x] **Follow Editor Cursor**: see [element-inspector.md](element-inspector.md); status line shown in the header.
  - done: toolbar toggle runs `dockside.inspect.followEditorCursor.toggle`; `inspector/followStatus` shown under the title.
  - core / protocol / extension / test: as there.
- [x] **Computed style table**: properties with the live overrides marked.
  - done: `style.get`; changed rows bold; "No style" when empty; reloaded on `style/target` and on each new tree.
  - core: `get` (`styleGet`).
  - protocol: `style.get`.
  - extension: table; overridden rows bold; "No style" empty state; refresh when `style/target` changes.
  - test: contract test with the fake runtime.
- [x] **Live edit**: change a value on the device.
  - done: double-click or Enter on a value; an empty value puts back the app's; a refused value says so.
  - core: `set` (`styleSet`, `parseStyleValue` on the runtime side).
  - protocol: `style.set`.
  - extension: edit cell → `style.set`; failure reverts the cell.
  - test: e2e: set `padding` on a card of `src/app/index.tsx`, assert the box model changed.
- [x] **Add Property**: name + value prompts.
  - done: an inline row (name, then value) instead of two input boxes.
  - core: `set`.
  - protocol: `style.set`.
  - extension: `dockside.style.addProperty` with two input boxes.
  - test: extension unit test of the command flow with stubbed `showInputBox`.
- [x] **Reset**: put back the app's own style for every overridden property.
  - done: `style.reset` puts back every override in the daemon.
  - core: `set(id, prop, null)` per override.
  - protocol: `style.set` with `value: null`.
  - extension: action enabled when overrides exist.
  - test: contract test.
- [x] **Element gone**: clear the selection when the screen changes.
  - done: the daemon drops the selection on a tree or route change when `style.get` finds nothing, and `style/target` carries the reason.
  - core: `dropIfGone` logic (route change or tree change → `get` returns null → clear with reason).
  - protocol: `style/target { id: null, reason }`.
  - extension: show the reason in the header.
  - test: e2e: select, navigate, assert the message.
- [x] **Box model**: diagram of margin, border, padding, size and flex.
  - done: HTML diagram with the BoxModelView colours, sides as `points()`, tooltip with the flex layout (`webview/style/boxModel.ts`).
  - core: `LayoutOverlayService.boxModel` (`boxModel` runtime handler).
  - protocol: `layout.boxModel`.
  - extension: SVG diagram like `BoxModelView` (`auto` for unset sides, points formatted like `points()`),
    tooltip with flex details.
  - test: webview snapshot test using `OverlaysTest` values.
- [x] **Layout overlay**: outlines of every view, margin and padding of the focus, following the app.
  - done: `layout.setEnabled`, `layout/overlay`; an SVG layer over the screen (`LayoutLayer.tsx`), toggled from the device toolbar or the Styles toolbar.
  - core: `setEnabled` polling, focus = hovered element (Inspect) else Styles target.
  - protocol: `layout.setEnabled`, `layout/overlay`.
  - extension: device view paints outlines for every box and the focus's margin, border, padding, content
    and flex gap in the browser devtools colours `OverlayPainters` uses (copied as CSS constants).
  - test: `runtime-js/test/overlays.test.ts` remains; e2e toggles the overlay and checks events arrive while
    scrolling.
- [x] **Write to Code: inline object**: replace, add and remove properties in `style={{ … }}`.
  - done: `src/style/styleWriter.ts` (`planStyleEdit`), unit tests in `test/unit/styleWriter.test.ts`.
  - core: `location` (the element's project source frame).
  - protocol: `style.get` → `location`; changes are the overrides held by the extension.
  - extension: find the `JsxAttribute` `style`, its `ObjectLiteralExpression`; replace initializer text of
    existing `PropertyAssignment`s, delete removed ones with their comma and following whitespace, insert
    missing ones after the last property (or inside an empty `{}`); values through the `jsValue` port.
  - test: shared fixtures (see Core work) run by `vitest`/`mocha` in `vscode/` and by the Kotlin suite.
- [x] **Write to Code: StyleSheet entry**: `style={styles.card}` edits `card` in `StyleSheet.create`.
  - done: same file, or a named import resolved with `ts.resolveModuleName` and the app's tsconfig (so `@/` aliases work).
  - core: none.
  - protocol: none.
  - extension: resolve `styles` to a `VariableDeclaration` whose initializer is a call with an object
    argument (same file first; through the type checker for imports), then the `card` property's object.
  - test: fixtures with same-file and imported style sheets; label "StyleSheet entry styles.card".
- [x] **Write to Code: arrays and new styles**: last object of `[a, {…}]`; append `{…}` to an array without an
  - done: every branch of `StyleCodeWriter.edit`, each with a unit test.
  object; wrap another expression as `[expr, {…}]`; insert `style={{…}}` after the tag name when there is none.
  - core: none.
  - protocol: none.
  - extension: as above; result labels "style array" / "new style".
  - test: fixtures for each branch of `StyleService.edit`.
- [x] **Write to Code: feedback**: "Written to file:line (what)"; not in the project; style not editable.
  - done: the plugin's messages; one `WorkspaceEdit`, then the files are saved; a file with unsaved changes is refused.
  - core: `location` returns null outside project source.
  - protocol: none.
  - extension: info messages identical to `StylePanel`; the written file is saved and Fast Refresh applies it;
    overrides cleared after a successful write.
  - test: e2e on both platforms: change `padding`, Write to Code, assert the file diff and that the device keeps
    the new value after Fast Refresh.

## Settled during the work

- Styles is a tab of the Dockside panel webview (Inspect → Styles), with its toolbar in the page: no
  `dockside.styles` view and no view-title commands.
- Protocol as built: `style.getTarget`, `style.select { id? }`, `style.get { id }` → `{ styles? }` (the location is
  resolved by the daemon), `style.set { id, prop, value? }` → `{ applied }`, `style.reset { id }`, event
  `style/target { id?, reason? }`; `layout.getState`, `layout.setEnabled { on }` → `{ on, overlay? }`,
  `layout.boxModel { id }` → `{ box? }`, event `layout/overlay { on, overlay? }`. No `style.jsValue`: the extension
  ports `jsValue`.
- Selecting in the element tree uses `components.select`, as the Components tab does.
- Write to Code is the webview's local request `view.writeStyle`, answered by the extension
  (`src/style/writeToCode.ts`); the overrides stay on the device after a write, as in the plugin.
- A removed property takes its comma but not the space after it, as the plugin's writer does; the unit test pins it.
- The shared Kotlin/TS fixture set was not built: the TS writer has its own unit tests, one per branch of
  `StyleCodeWriter.edit`.
- A file with unsaved changes is refused ("Save it first"), since the running app's lines come from the saved file.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`style/`, `overlay/LayoutOverlayService.kt`)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md)
- [foundations/editor-integration.md](../foundations/editor-integration.md) (JSX at line, style edit, `WorkspaceEdit`)
- [foundations/webview-ui.md](../foundations/webview-ui.md), [foundations/testing.md](../foundations/testing.md)
- [run-debug/device.md](../run-debug/device.md) (overlay painting)
- [element-inspector.md](element-inspector.md), [components-tree.md](components-tree.md)

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. Open Styles, Pick on Device, click a card on the home screen: its style and box model appear.
2. Change `padding` to 24 and add `borderRadius` 12: the device updates at once.
3. Reset: the card is back as the app draws it.
4. Change it again and Write to Code: `src/app/index.tsx` (or the style sheet it uses) is edited, saved, and the
   device keeps the value after Fast Refresh; one Undo reverts the edit.
5. Pick an element with no `style` attribute and write a change: `style={{ … }}` is inserted.
6. Turn on the Layout overlay and scroll: outlines follow; the focus shows margin and padding.
7. Navigate to another screen: "The device's screen changed: choose an element again."

## Acceptance results

- Integration check "edits an element's style live, shows its box model and layout, and writes it to the code":
  - iOS (iPhone 17): ThemedView › RCTView at themed-view.tsx:15; paddingTop 2 → 24 in the box model; overlay
    with the focus and 51 boxes; "Written to themed-view.tsx:15 (style array)"; after navigating to /explore:
    "The device's screen changed: choose an element again."
  - Android (Medium_Phone_API_37.0): same results, 50 boxes.
- By hand (iOS): Pick on Device on "Fresh start" selected ThemedText › RCTText and showed the box model
  (72 × 28.3) and the property table; editing fontSize to 24 resized the text at once and the title read
  "changed on the device: fontSize"; the Layout overlay outlined every view with the focus labelled
  "ThemedText › Text 114 × 28.3"; Reset put fontSize back to 14.

## Gaps, risks, open questions

- Two implementations of the write-back (PSI and TS AST) can drift; the shared fixture set is the guard.
- Resolving `styles.card` across files needs a TS `Program` for the project; for plain JS projects use
  `allowJs`. Cost of building the program on demand: measure, else fall back to same-file resolution only.
- Formatting: inserted text follows the JetBrains output (`, prop: value`); running the user's formatter
  afterwards is not done in either IDE.
- If the file has unsaved changes the location line from the running bundle may not match the editor buffer;
  JetBrains has the same limitation. Show a warning when the document is dirty.
