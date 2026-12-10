# Editor integration

**Phase:** P0 · **Status:** done (the planned shared TypeScript layer became per-feature helpers; method names in the
tables were the plan, the sub-features below name what was built)

## Goal

Everything Dockside does with the source code (gutter buttons, warnings as you type, quick fixes, finding the
JSX under the cursor, writing styles back) uses IntelliJ's PSI today. VS Code has no PSI. This document
defines one TypeScript layer in the extension, built on the TypeScript compiler API, that answers the same
questions, and maps each PSI use to the VS Code feature that shows it: CodeLens, Diagnostics, CodeActions and
`WorkspaceEdit`. `core` stays free of source parsing; the daemon asks this layer through the `editor.*` reverse
requests when it needs an answer ([daemon-protocol.md](daemon-protocol.md)).

## JetBrains reference

Every PSI use site, by feature (all paths under `plugin/src/main/kotlin/dev/dockside/`):

| # | Use site | What it does with PSI | Registered as |
|---|---|---|---|
| 1 | `preview/PreviewLineMarkerProvider.kt` | a ▶ gutter icon on each `preview(...)` call from `dockside-preview` (the `preview` identifier of a `JSCallExpression`); click shows it on the device, saving the file first | `codeInsight.lineMarkerProvider` in `plugin.xml` |
| 2 | `preview/DeclaredProps.kt` | the props a previewed component declares: from the `preview()` call at a line, the JSX element (or the one its wrappers wrap), the component through imports, `const X = (…) => …`, `memo` and `forwardRef`, its props type, defaults from a destructured parameter, string unions as choices; also `callCount(path)` | called by `preview/PreviewService.kt` and the Previews panel |
| 3 | `style/StyleService.kt` (`writeToCode`, `edit`, `styleSheetEntry`, `setProperties`) | writes changed style properties into the JSX at a location: inline style object, `StyleSheet.create` entry (`styles.card`), style array, or a new style; removes a property with its comma | Styles panel, "Write to Code" |
| 4 | `inspector/ElementLocator.kt` | "Follow Editor Cursor": a caret listener finds the JSX tag under the cursor and selects the element on the device created by it; ignores moves the plugin made itself | `EditorFactory` caret listener, setting `dockside.followEditorCursor` |
| 5 | `inspector/InspectorService.kt` | opens a source location (`OpenFileDescriptor`) | used by the inspector, logs, crashes, profiler |
| 6 | `a11y/editor/AccessibilityJsxInspection.kt` + `a11y/editor/JsxA11y.kt` | the accessibility rules that can be told from code, on React Native elements written directly in JSX, with quick fixes (add, remove or rename an attribute, underline a link, "fix all … in file") | `localInspection` `DocksideAccessibility` (WARNING) |
| 7 | `a11y/editor/AuditIssueAnnotator.kt` | the last device audit's issues on the JSX elements that created them (`tagAt(file, line)`), with the same fixes | `externalAnnotator` |
| 8 | `a11y/AccessibilityService.kt` (`spreadsProps`) | whether the tag at an issue's line spreads props (`{...props}`), to move the issue to the wrapper's usage | internal; becomes a text scan in `core` ([core-extraction.md](core-extraction.md)) |
| 9 | `l10n/HardcodedTextInspection.kt` | text written in JSX in a file that imports `react-native`, when the app uses an i18n library | `localInspection` `DocksideHardcodedText` (WEAK WARNING) |
| 10 | `l10n/TranslationService.kt` | reads unsaved editor texts; edits a translation file inside a write command | Localization panel, MCP |
| 11 | `health/ProjectHealthInspection.kt` | `ProjectHealth` issues on `package.json` and `app.json` (JSON PSI), with fixes: set the expected version, add or remove a config plugin | `localInspection` `DocksideProjectHealth` (WARNING, JSON) |
| 12 | `health/LegacyArchitectureInspection.kt` | old-architecture API uses found by `NewArchitecture.scan(file, text)`, outside `node_modules` | `localInspection` `DocksideLegacyArchitecture` (WEAK WARNING) |
| 13 | `health/HealthService.kt` | writes an upgrade's new `package.json` into the document | Upgrade action |
| 14 | `crash/CrashService.kt` (`FilenameIndex`) | finds a Java file by name for a crash frame | becomes a folder walk in `core` |

The inspection descriptions shown in the IDE's settings are in
`plugin/src/main/resources/inspectionDescriptions/` (`DocksideAccessibility.html`, `DocksideHardcodedText.html`,
`DocksideLegacyArchitecture.html`, `DocksideProjectHealth.html`).

## Core work

`core` keeps the logic that is not about syntax trees: `ProjectHealth`, `NewArchitecture.scan`, the
upgrade plan, `StyleService.jsValue`, `DeclaredProps.classify` / `defaults` / `splitUnion` (pure text),
The daemon exposes them and calls the editor layer
back:

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `health.issues` | request | `{ path }` → `{ issues: [{ message, jsonPath, fix? }] }` |
| `health.legacyApis` | request | `{ path, text }` → `{ uses: [{ line, column, message }] }` |
| `a11y/locations` | event | `{ issues: [{ rule, message, severity, path, line }] }` (the last audit, mapped to source) |
| `inspector.elementsAt` | request | `{ path, line, column }` → `{ elements: [{ id, name, host }] }` |
| `editor.unsavedDocuments` | reverse request | `{ paths }` → `{ documents: [{ path, text }] }` |
| `editor.applyEdits` | reverse request | `{ label, edits: [{ path, range, newText }] }` → `{ applied }` |
| `editor.previewCallCount` | reverse request | `{ path }` → `{ count? }` |
| `editor.declaredProps` | reverse request | `{ path, line }` → `{ props: [{ name, typeText, optional, defaultText? }] }` |
| `editor.openLocation` | reverse request | `{ path, line, column }` → `{}` |

## VS Code surface

### The TypeScript layer (`vscode/src/editor/`)

- **Parsing**: the `typescript` package bundled with the extension (not the workspace's copy, so the version is
  known). `ts.createSourceFile(path, text, Latest, true, TSX or JSX by extension)` on the document's current
  text. Cheap: used for everything except types. Parsed files are cached per document version.
- **Types**: a `ts.LanguageService` per `tsconfig.json` (or `jsconfig.json`, else the file's folder), created
  lazily the first time `editor.declaredProps` asks, fed with open documents' text and versions
  (`vscode/src/editor/codeModel.ts`). The bundled compiler has no lib files: they come from the project's
  `node_modules/typescript/lib` (or a parent's), else from the TypeScript VS Code ships
  (`<appRoot>/extensions/node_modules/typescript/lib`), else `noLib`. Used only for props types.
- **JSX helpers** (the PSI helpers of `JsxA11y.kt` and `AuditIssueAnnotator.tagAt` in TypeScript):
  `tagAt(sourceFile, line)`, `attr(tag, ...names)`, `raw(attr)`, `literal(attr)`, `hasContentText(tag)`,
  `reactNativeImports(sourceFile)`, `nameRange(tag)` (the range to underline), `suggestedLabel(tag)` with the
  icon label table.
- **Edits**: helpers that return `TextEdit`s (add, remove, rename an attribute; set or remove an object
  property with its comma; add a style entry) on ranges from the AST, converted with
  `document.positionAt(offset)`. Applied through one `WorkspaceEdit` and `workspace.applyEdit`, so undo and
  open editors stay right.

### Mapping

| # | PSI use | VS Code feature |
|---|---|---|
| 1 | preview line marker | `CodeLensProvider` on JavaScript and TypeScript (React) files: a "▶ Show on device" lens above each `preview(...)` call imported from `dockside-preview`; command `dockside.preview.show { path, line }` (saves the document first); `onDidChangeCodeLenses` fires when the app connects or disconnects |
| 2 | `DeclaredProps` | `editor.declaredProps` and `editor.previewCallCount`, answered with the AST (count, the target element through wrappers, the component through imports, `memo` and `forwardRef`) and the type checker (`getTypeAtLocation` on the props parameter, its properties, optionality, union members) |
| 3 | `StyleService.writeToCode` | a command the Styles webview calls (`dockside.style.writeToCode { location, changes }`): finds the tag at the location, then the inline object, the `StyleSheet.create` entry, the array, or adds a style; one `WorkspaceEdit`; reports what was edited back to the webview |
| 4 | caret follow | `window.onDidChangeTextEditorSelection` (debounced 150 ms), `tagAt` for the opening tag under the cursor, `inspector.elementsAt`, then select; a flag skips the selection change the extension caused itself (as `ignoreNextNavigation`); setting `dockside.inspector.followEditorCursor` |
| 5 | open location | `editor.openLocation`: `window.showTextDocument(uri, { selection })` |
| 6 | a11y inspection | a `DiagnosticCollection` `dockside-accessibility`, refreshed on `onDidChangeTextDocument` (debounced) and on open; severity Warning; `code` = rule id; `CodeActionProvider` returning `CodeActionKind.QuickFix` actions with a `WorkspaceEdit` per fix, plus "Fix all '<rule>' in file" |
| 7 | audit annotator | the same collection, plus entries from `a11y/locations` at `tagAt(line)`; an issue already reported from the code is not shown twice (as the annotator skips it today) |
| 9 | hardcoded text | `DiagnosticCollection` `dockside.l10n`, severity Information, on `JsxText` in files importing `react-native`, only when the app uses an i18n library (read from `package.json` in the extension) |
| 10 | translation edits | `editor.unsavedDocuments` (text of dirty `workspace.textDocuments` for the asked paths) and `editor.applyEdits` |
| 11 | project health | `DiagnosticCollection` `dockside.health` on `package.json` and `app.json`, ranges found with `jsonc-parser` from `jsonPath`; CodeActions "Change to <version>", "Add <plugin> to plugins", "Remove <plugin> from plugins" built with `jsonc-parser` `modify` |
| 12 | legacy architecture | `dockside.arch` collection, Information severity, from `arch.scanText` on save and open |
| 13 | upgrade write | `vscode.diff` of the current file and the proposed text (a virtual document), then `editor.applyEdits` when accepted |

### Rule logic: one copy or two

The accessibility rules (`AccessibilityJsxInspection.problems`, about 100 lines) and the fixes table
(`JsxA11y.fixesFor`: `missing-role`, `touch-only`, `heading-not-marked`, `missing-label`, `image-label`,
`input-label`, `placeholder-label`, `input-purpose`, `no-font-scaling`, `max-font-scale`,
`keyboard-unreachable`, `adjustable-no-actions`, `link-colour-only`, `pointer-down`) work on PSI tags, so they
cannot move to `core` as they are. Two options:

- **Port to TypeScript** and keep both copies in step with shared test cases: a JSON file of JSX snippets and
  expected rule ids, read by `AccessibilityJsxInspectionTest` in the plugin and by the extension's unit tests.
  Runs as you type with no round trip.
- **Neutral model in `core`**: the extension extracts `{ component, attributes: { name: raw }, hasText, … }`
  per element and the daemon runs the Kotlin rules. One copy of the rules, but a daemon round trip per edit.

Recommendation: port to TypeScript with shared test cases. Messages and the EN 301 549 clause mapping stay
identical; they come from the same table.

## Sub-features

- [x] **TypeScript layer**: parsing cache, JSX helpers, edit helpers (done per feature, not as one module:
  `editor/codeModel.ts`, `a11y/jsxA11y.ts`, `style/styleWriter.ts`, `inspector/jsx.ts` (the only cache, by text),
  `health/healthJson.ts`; each with its unit tests).
  - core: none.
  - protocol: none.
  - extension: planned as `vscode/src/editor/ast.ts`, `jsx.ts`, `edits.ts`; not created.
  - test: unit tests on fixture files (inline styles, `StyleSheet.create`, arrays, wrappers, `memo`,
    `forwardRef`).
- [x] **Open location** (`editor.openLocation`) (done: `src/editor/handlers.ts`, core `Editors.openAtLine` via
  `ClientEditors`; webview links use `dockside.openSource`; integration check "opens a log link in the editor").
  - core: `StackFrame` from the inspector and others.
  - protocol: `editor.openLocation`.
  - extension: `showTextDocument` with a selection; core converts to the protocol's 0-based lines.
  - test: a log link opens the right line.
- [x] **Unsaved documents and edits** (`editor.unsavedDocuments`, `editor.applyEdits`) (done: `src/editor/handlers.ts`,
  one `WorkspaceEdit`, dirty files saved after; core `Editors` with `DiskEditors` fallback; used by translations
  and the health upgrade).
  - core: the `Editors` interface (`core/.../core/code/Editors.kt`), `ClientEditors` in the daemon.
  - protocol: the two reverse requests.
  - extension: reads `workspace.textDocuments` (dirty only); one `WorkspaceEdit` per request, `applied` from
    `workspace.applyEdit`.
  - test: edit a translation while its file has unsaved changes; both the unsaved text and the edit survive.
- [x] **Preview CodeLens** (use 1).
  - done: `PreviewLenses` in `vscode/src/preview/PreviewControl.ts`, command `dockside.preview.showAt`
    (`preview.showAt { file, line }`); see [component-previews.md](../inspect/component-previews.md).
  - core: none.
  - protocol: `preview.showAt` (in `inspect/component-previews.md`).
  - extension: the `CodeLensProvider` and `dockside.preview.showAt`.
  - test: a lens appears above each `preview(` call in `examples/expo-app`'s preview files; none for a
    `preview` that is not imported from `dockside-preview`.
- [x] **Declared props** (use 2).
  - done: `vscode/src/editor/codeModel.ts`; the daemon classifies with `DeclaredProps.classify` and `literal`;
    7 unit tests in `vscode/test/unit/codeModel.test.ts`.
  - core: `PreviewSource` binding; `classify`, `defaults`, `splitUnion` stay in Kotlin.
  - protocol: `editor.declaredProps`, `editor.previewCallCount`.
  - extension: the AST walk and the type checker query.
  - test: the cases of `plugin/src/test/kotlin/dev/dockside/preview/DeclaredPropsTest.kt`, ported.
- [x] **Style write-back** (use 3) (done: `style/styleWriter.ts` `planStyleEdit`, `style/writeToCode.ts`, called
  through the webview's `view.writeStyle`; refuses dirty files; `styleWriter.test.ts`).
  - core: `StyleService.location`, `jsValue`.
  - protocol: none; the webview sends `view.writeStyle { location, overrides }`.
  - extension: `writeStyleToCode`.
  - test: inline, `StyleSheet.create`, array and new style cases; a removed property takes its comma.
- [x] **Follow editor cursor** (use 4) (done: `InspectorControl.cursorMoved` + `jsxTagAt`, `inspector.locateJsx`,
  `inspector.setFollow`; debounce and self-move skip in core `ElementLocator`; setting
  `dockside.inspector.followEditorCursor`).
  - core: `ElementLocator`.
  - protocol: `inspector.locateJsx`, `inspector.setFollow`.
  - extension: the selection listener and the self-move flag.
  - test: moving the cursor into a `<View>` outlines it on the device; opening code from a device click does
    not change the selection.
- [x] **Accessibility diagnostics and fixes** (uses 6 and 7).
  - done: `vscode/src/a11y/jsxA11y.ts` (rules and fixes) and `vscode/src/a11y/A11yControl.ts` (collection
    `dockside-accessibility`, quick fixes, `source.fixAll.dockside`); the Kotlin test cases are ported to
    `vscode/test/unit/jsxA11y.test.ts` rather than shared as JSON; see
    [accessibility.md](../inspect/accessibility.md).
  - core: `a11y/locations` event.
  - protocol: as above.
  - extension: collection `dockside-accessibility`, the rules in TypeScript, CodeActions.
  - test: the cases of `plugin/src/test/kotlin/dev/dockside/a11y/editor/AccessibilityJsxInspectionTest.kt`
    as shared JSON, passing on both sides.
- [x] **Hardcoded text diagnostic** (use 9).
  - done: `vscode/src/l10n/hardcodedText.ts` (`usesI18n` reads the nearest `package.json` in the extension, no
    daemon method) and `vscode/src/l10n/L10nControl.ts` (collection `dockside.l10n`); see
    [translations.md](../ship/translations.md).
  - test: the cases of `plugin/src/test/kotlin/dev/dockside/l10n/HardcodedTextInspectionTest.kt`.
- [x] **Project health diagnostics and fixes** (uses 11 and 12) (done: `health/HealthControl.ts`, collection
  `dockside.health` with QuickFixes, `healthJson.ts`; legacy APIs in `arch/ArchControl.ts`, collection
  `dockside.arch`, Information).
  - core: `ProjectHealth`, `NewArchitecture.scan`.
  - protocol: `health.check`, `arch.scanText`.
  - extension: collections `dockside.health` and `dockside.arch`, `jsonc-parser` edits.
  - test: the cases of `plugin/src/test/kotlin/dev/dockside/health/ProjectHealthTest.kt` and
    `LegacyArchitectureInspectionTest.kt`.
- [x] **Upgrade preview** (use 13) (done: `HealthControl.showDiff`, a virtual document and `vscode.diff`;
  `health.apply` writes through `editor.applyEdits`).
  - core: the upgrade plan with the new text.
  - protocol: `health.plan`, `health.applied`, then `health.apply` → `editor.applyEdits`.
  - extension: `vscode.diff` on a virtual document, then apply.
  - test: the diff opens; accepting writes `package.json`.

## Depends on

- [daemon-protocol.md](daemon-protocol.md), [core-extraction.md](core-extraction.md),
  [extension-shell.md](extension-shell.md).

## Acceptance

On `examples/expo-app`, in VS Code:

- A `<Pressable>` without `accessibilityRole` is underlined; the quick fix adds `accessibilityRole="button"`.
- After an audit on the device, its issues appear in the Problems view on the lines that create them.
- A ▶ lens above a `preview(` call shows the component on the device; the props form lists optional props.
- "Write to Code" in Styles changes `styles.card` in the source, and Undo reverts it.
- A wrong Expo package version in `package.json` is underlined, and "Change to <version>" fixes it.

## Gaps, risks, open questions

- Verified with Context7: `registerCodeLensProvider` and `onDidChangeCodeLenses`, `registerCodeActionsProvider`
  returning `CodeAction`s of kind `QuickFix` with a `WorkspaceEdit`, `createDiagnosticCollection`, Hint
  diagnostics, and the `vscode.diff` command. Not checked: `onDidChangeTextEditorSelection` details,
  `workspace.applyEdit` with a label, and asking VS Code's own TypeScript server instead of a second
  `LanguageService` (which would save memory on large apps).
- A second `LanguageService` doubles type-checking memory for big projects. Keep it lazy and drop it after a
  few minutes without use.
- Two copies of the accessibility rules can drift. The shared JSON test cases are the guard.
- PSI resolved imports through the IDE's index; the TypeScript layer resolves through `tsconfig` paths and
  `node_modules`. Path aliases (`@/components`) must resolve the same way Metro does; Expo apps set them in
  `tsconfig.json`, which the `LanguageService` reads.
