# Component previews

**Phase:** P3 · **Status:** not started

## Goal

Components registered with `preview(...)` from `dockside-preview` get a **▶ Show preview** CodeLens above the
call; clicking it saves the file and shows that component alone on the device. A Previews view lists every
registered preview, shows the selected one, and offers a props form built from what the element sets and what
the component's props type declares (booleans as checkboxes, numbers, strings, string unions as a dropdown).
The **Preview Matrix** captures the preview in light and dark mode, at the largest text size, in a narrow
(320 pt) frame and in landscape, then restores the device. **Save Baseline** / **Compare with Baseline**
capture every preview and show the ones that changed. Parity with the JetBrains Previews tab; the gutter icon
becomes a CodeLens and the PSI type lookup (`DeclaredProps`) becomes the TypeScript type checker.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/preview/PreviewLineMarkerProvider.kt` (`LineMarkerProvider` on the
  `preview` identifier of an unqualified `JSCallExpression`, only in files mentioning `dockside-preview`; saves
  the document, `showAt(file, line)`, warning notification on failure)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/preview/PreviewService.kt` (`list` through
  `__DOCKSIDE_PREVIEW__.list()` and symbolicated `callSite`, `latest` (keep the last N registrations per file,
  N = `preview(` calls in the file now), `showAt` (±1 line, one reload and retry), `show`, `setFrame`, `props`,
  `merge`, `setProps`, `close`, `open` state)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/preview/DeclaredProps.kt` (PSI: `JSCallExpression` nearest the
  line, argument `JSReferenceExpression` or JSX `XmlTag` → `target` (unwrap single-child wrappers) → resolve
  through `ES6ImportedBinding`, `ES6ImportExportSpecifier`, `JSVariable`, `memo`/`forwardRef` calls →
  `JSFunction` → first parameter's record type; `defaults` from destructuring, `classify`, `splitUnion`,
  `callCount`)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/preview/PreviewCapture.kt` (`matrix`, `grid`, `saveBaseline`,
  `compare`, `baselineDir` = `.dockside/previews/<platform>`, `withoutStatusBar`, `diff` with tolerance 24,
  `thumbnail`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/PreviewsPanel.kt` (actions Refresh, Show on Device, Preview
  Matrix, Previews: Save Baseline, Previews: Compare with Baseline, Screen Tour submenu, Stop; props form;
  comparison list "Compare with Baseline lists the previews here")
- Package: `packages/preview/index.d.ts`, `packages/preview/index.js` (`preview(element, { id, title, wrapper,
  layout, width, height })`, the `__DOCKSIDE_PREVIEW__` global)
- MCP: `rn_previews`, `rn_preview_show`, `rn_preview_close` in `plugin/src/main/kotlin/dev/dockside/mcp/DebugTools.kt`
- Tests: `plugin/src/test/kotlin/dev/dockside/preview/DeclaredPropsTest.kt`
- Screen Tour (same panel) is planned in [ship/screen-tour.md](../ship/screen-tour.md).

## Core work

`PreviewService` (minus PSI) and `PreviewCapture` move to `core`; `BufferedImage` work stays (the daemon is a
JVM). The two PSI calls become an injected `SourceModel` interface in `core`:

- `previewCallCount(file): Int?` (used by `list` → `latest`)
- `declaredProps(file, line): List<Declared>` (used by `props`)

The JetBrains plugin implements `SourceModel` with today's `DeclaredProps`. In VS Code the daemon calls the
extension back (JSON-RPC request from server to client), and the extension answers with the TS compiler API.
`DeclaredProps.classify`, `defaults` and `splitUnion` are pure: they move to `core` and the extension sends raw
type text, so both IDEs classify identically.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `preview.list` | request | `{}` → `{ previews: [{ id, title, location?: { file, line, column } }] }` |
| `preview.showAt` | request | `{ file, line }` → `{ shown: true } \| { shown: false, message }` |
| `preview.show` | request | `{ id }` → same |
| `preview.close` | request | `{}` → `{}` |
| `preview.props` | request | `{ id }` → `{ props: [{ name, type: "boolean"\|"number"\|"string"\|"function"\|"object", editable, value: Json, set: boolean, choices: string[] }] }` |
| `preview.setProps` | request | `{ id, values: Record<string, Json> }` (`null` removes the IDE's value) → `{ applied: boolean }` |
| `preview.matrix` | request | `{ id }` → `{ image: string /* PNG path of the grid */, shots: [{ label }] }` (progress through `task/progress`) |
| `preview.saveBaseline` | request | `{ ids?: string[] }` → `{ saved: number, dir }` |
| `preview.compare` | request | `{ ids?: string[] }` → `{ results: [{ preview, changedShare, changed, baselineMissing, problem?, diffImage?: string }] }` |
| `preview.stop` | request | `{}` → `{}` (cancels matrix, baseline or tour; device settings restored) |
| `preview/open` | event | `{ id, title } \| null` |
| `editor.previewCallCount` | request (daemon → extension) | `{ file }` → `{ count: number \| null }` |
| `editor.declaredProps` | request (daemon → extension) | `{ file, line }` → `{ props: [{ name, typeText, optional, defaultText? }] }` |

Long tasks report through the shared `task/progress` event defined in
[daemon-protocol.md](../foundations/daemon-protocol.md) (`{ task, text }`, e.g. "Capturing Dark…").

## VS Code surface

- CodeLens provider for `javascriptreact`, `typescriptreact`, `javascript`, `typescript` (replaces
  `PreviewLineMarkerProvider`): one lens "▶ Show preview" per unqualified `preview(` call in files that import
  `dockside-preview`; command `dockside.preview.showAt` with `{ uri, line }` saves the document
  (`TextDocument.save()`) then calls `preview.showAt`; failure → `window.showWarningMessage("Could not show the
  preview", …)`.
- Webview view `dockside.previews`: list, props form, matrix image, comparison list with diff thumbnails.
- Commands: `dockside.preview.refresh`, `dockside.preview.show`, `dockside.preview.close`,
  `dockside.preview.matrix`, `dockside.preview.saveBaseline`, `dockside.preview.compareBaseline`,
  `dockside.preview.stop`.
- Long tasks run under `window.withProgress({ location: ProgressLocation.Notification, cancellable: true })`;
  cancel maps to `preview.stop`.
- Editor APIs: TS `Program` + `TypeChecker` for declared props ([editor-integration.md](../foundations/editor-integration.md)).

## Sub-features

- [ ] **CodeLens on `preview(...)`**: show the preview from the editor.
  - core: `showAt` (match ±1 line; reload once and retry when not found; messages kept).
  - protocol: `preview.showAt`.
  - extension: CodeLens provider using the TS AST (`CallExpression` whose expression is the identifier
    `preview`), refresh on document change; save before calling.
  - test: extension unit test on fixtures (qualified `x.preview(` ignored, files without the import ignored);
    e2e: click the lens in `examples/expo-app/src/app/dev-lab.tsx`, assert `preview/open`.
- [ ] **Previews list**: registered previews, newest registration per call site.
  - core: `list`, `latest` with `SourceModel.previewCallCount`.
  - protocol: `preview.list`, `editor.previewCallCount`.
  - extension: count `preview(` calls in the file's current AST; list view with title and file:line, double-click
    opens the call.
  - test: Kotlin unit test of `latest` stays; contract test that `editor.previewCallCount` is called once per file.
- [ ] **Show / close on device**: open one preview, go back to the app.
  - core: `show`, `close`, `open` state.
  - protocol: `preview.show`, `preview.close`, `preview/open`.
  - extension: toolbar actions; the device view shows "Preview: <title>" while open.
  - test: e2e on both platforms.
- [ ] **Props form from TS types**: element props merged with declared ones.
  - core: `props` + `merge` + `classify`/`defaults`/`splitUnion` (moved from `DeclaredProps`).
  - protocol: `preview.props`, `editor.declaredProps`.
  - extension: find the `preview(` call nearest the line; argument identifier or JSX element (unwrap wrappers as
    `DeclaredProps.target`: single child tag, no text, no editable attribute, at most 10 levels); resolve the
    component symbol through imports/aliases (`checker.getAliasedSymbol`), variables, `memo`/`forwardRef`
    calls (depth 6); take the first parameter's type (`checker.getTypeOfSymbolAtLocation`), its properties
    minus `children`/`key`/`ref`, `checker.typeToString` as `typeText`, `optional` from the symbol flag, default
    text from the destructuring pattern.
  - test: port the cases of `DeclaredPropsTest` to an extension unit test with the same expected
    `Declared` lists.
- [ ] **Edit props live**.
  - core: `setProps`.
  - protocol: `preview.setProps`.
  - extension: form controls (checkbox, number, text, dropdown for choices), "not set" state, reset to remove.
  - test: e2e: toggle a boolean prop of a lab preview, assert the device changes.
- [ ] **Preview Matrix**: light, dark, largest text, narrow 320 pt, landscape; device restored even when stopped.
  - core: `PreviewCapture.matrix`, `grid`.
  - protocol: `preview.matrix`, `task/progress`, `preview.stop`.
  - extension: progress notification, result image in the view (webview `asWebviewUri` of the PNG in the
    daemon's temp folder, the folder added to `localResourceRoots`).
  - test: e2e on both platforms; check `DeviceSettingsService` restored appearance and text size afterwards.
- [ ] **Save Baseline**: one PNG per preview in `.dockside/previews/<platform>/` (status bar cut).
  - core: `saveBaseline`.
  - protocol: `preview.saveBaseline`.
  - extension: command + progress; message "N previews saved".
  - test: e2e asserts the files exist with the `<title>-<file>-<line>.png` names.
- [ ] **Compare with Baseline**: changed previews with a diff thumbnail; missing baselines listed.
  - core: `compare`, `diff`, `thumbnail`.
  - protocol: `preview.compare`.
  - extension: list sorted changed first; clicking shows the diff image and offers "Show on Device".
  - test: unit test of `diff` stays in Kotlin; e2e changes a lab colour and expects that preview flagged.
- [ ] **Stop**: cancel any running matrix, baseline or tour.
  - core: cancellation with `NonCancellable` restore.
  - protocol: `preview.stop`.
  - extension: progress cancel button and toolbar action.
  - test: e2e cancels mid-matrix and checks the device is back in portrait and light mode.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`preview/`, the `SourceModel` interface)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md) (server-to-client requests, `task/progress`)
- [foundations/editor-integration.md](../foundations/editor-integration.md) (CodeLens, TS type checker)
- [foundations/webview-ui.md](../foundations/webview-ui.md)
- [run-debug/device.md](../run-debug/device.md), [run-debug/run.md](../run-debug/run.md) (reload),
  [run-debug/device-settings.md](../run-debug/device-settings.md) (appearance, text size, rotation)
- [ship/screen-tour.md](../ship/screen-tour.md) shares the capture code

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. Open `src/app/dev-lab.tsx` (or `src/shop/components.tsx`): a "▶ Show preview" lens sits above each
   `preview(` call. Click one: the component is shown alone.
2. The Previews view lists the same previews; editing the file and saving keeps one entry per call.
3. The props form shows declared optional props that the element does not set; toggling one updates the device.
4. Preview Matrix produces five pictures (four on a device without rotation) and the device is back as before.
5. Save Baseline, change a colour in a previewed component, Compare with Baseline: only that preview is flagged.

## Gaps, risks, open questions

- Server-to-client requests (`editor.*`) mean MCP tools that list previews (`rn_previews`) need the VS Code
  window open; with no extension attached, `previewCallCount` returns null and `latest` keeps every
  registration (the JetBrains fallback when the file cannot be read).
- TS type text differs from IntelliJ's presentable text (`"sm" | "md"` vs `'sm' | 'md'`); `classify` accepts
  both quote styles, but the fixture tests must cover it.
- Plain JS components with PropTypes or no types give no declared props in either IDE.
- CodeLens adds a line above each call, unlike a gutter icon; a gutter decoration cannot be clicked in VS Code,
  so CodeLens is the only clickable option.
