# Translations

**Phase:** P4 · **Status:** done

## Goal

In VS Code, a Localization view gives what the JetBrains Localization tab gives, in two parts. **Screen**: switch
the app's own language (iOS app defaults, Android per-app locales; the app restarts), go back to the system
language, find the texts of the current screen that stay the same in another language, and check the layout with
pseudo-localized text (accented, 40% longer) through the accessibility audit's cut-off and overlap checks.
**Translations**: the app's catalogs found without running it (JSON by language, TypeScript/JavaScript objects
keyed by language, iOS `.strings`, Android `strings.xml`), one row per key and one column per language, problems
marked (missing, empty, not in the source language, placeholders that differ, same as the source, unused keys),
filters and search, values edited in place with the file's formatting kept, and the keys of the texts on the
screen. In the editor, a "Text not translated" warning on literal `<Text>` strings in apps that use an i18n
library. Sources: `docs/plugin-roadmap.md` §8 and `docs/plugin-roadmap-2.md` item 18. The catalog logic
(`l10n/Translations.kt`, about 800 lines) is already pure; the editor parts are rewritten.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/l10n/Translations.kt` (`Format`, `Kind`, `Entry`,
  `Language`, `Catalog`, `Problem`, `scan(root, read)`, `parseStrings`, `parseAndroid`, `placeholders`,
  `problem`, `summary`, `usage`, `unused`, `onScreen` → `ScreenMatch`, `setValue` → `Edit { file, offset, length,
  text }`, `apply`, `quoted`, the `ObjectReader` / `Lexer` used for JSON and code catalogs).
- Kotlin (IDE-bound): `plugin/src/main/kotlin/dev/dockside/l10n/TranslationService.kt` (reads unsaved editor text
  through `FileDocumentManager.unsavedDocuments`; `setValue` writes the `Edit` with `WriteCommandAction` into the
  `Document`, then saves it so Fast Refresh shows it; `open` uses `OpenFileDescriptor` at the entry's offset;
  `onScreen` with the screen's texts).
- Kotlin (IDE-bound, thin): `plugin/src/main/kotlin/dev/dockside/l10n/LocalizationService.kt` (`texts()` via the
  runtime's `layoutSnapshot`; `untranslated(locale)` switches language, waits for the app to answer `ping`, puts
  back the open preview or route, compares; `pseudoLayout()` via `setPseudoLocalization` + `layoutCompare`;
  `setPseudo(on)`).
- Kotlin (PSI): `plugin/src/main/kotlin/dev/dockside/l10n/HardcodedTextInspection.kt` (inspection
  `DocksideHardcodedText`, "Text not translated", WEAK WARNING; i18n `LIBRARIES` list, `usesI18n(path)`; uses
  `JsxA11y.reactNativeImports` from `plugin/src/main/kotlin/dev/dockside/a11y/editor/JsxA11y.kt`).
- Uses: `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`setLocale`, `resetLocale`,
  `appLocale`), `plugin/src/main/kotlin/dev/dockside/router/RouterService.kt`,
  `plugin/src/main/kotlin/dev/dockside/preview/PreviewService.kt`,
  `plugin/src/main/kotlin/dev/dockside/a11y/AccessibilityService.kt` (`parse`).
- runtime-js: `runtime-js/src/layout.ts` (`layoutSnapshot`, `layoutCompare` with `longerText`),
  `runtime-js/src/conditions.ts` (`setPseudoLocalization`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/LocalizationPanel.kt` (tab "Screen": language combo with fr-FR,
  de-DE, es-ES, it-IT, pt-BR, ar-SA, he-IL, ja-JP, zh-CN, ru-RU, editable; buttons **Switch Language**, **System
  Language**, **Find Untranslated Text**, **Check Layout (Pseudo)**, a "pseudo text on" checkbox; results list),
  `plugin/src/main/kotlin/dev/dockside/ui/TranslationsView.kt` (tab "Translations": catalog list with "All
  catalogs" and problem counts; filter combo **All keys / Keys to fix / Missing / Empty / Same as the source /
  Placeholders differ / Unused keys / On the screen**; search field; buttons **Refresh**, **Texts on Screen**,
  **Open in Editor**; a table edited by double-click, Enter writes; code values edited as code).
- MCP: `rn_translations` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt` (lists problems, writes a
  value).
- Tests: `plugin/src/test/kotlin/dev/dockside/l10n/TranslationsTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/l10n/HardcodedTextInspectionTest.kt`.
- Example: `examples/expo-app/src/lab/i18n` (catalogs with problems on purpose).

## Core work

- `Translations.kt` moves to `core` unchanged. It already takes a `read: (File) -> String`, which is what lets
  the VS Code side supply unsaved editor text.
- `TranslationService` is split:
  - core `TranslationCatalogs`: `scan(unsaved)`, `planEdit(catalogId, code, key, value, raw, unsaved)` → `Edit`,
    `onScreen(texts)`. No document writes in the daemon.
  - the extension owns the documents: it sends the text of dirty documents
    (`vscode.workspace.textDocuments.filter(d => d.isDirty)`) in place of `FileDocumentManager.unsavedDocuments`,
    and applies the returned `Edit` as a `WorkspaceEdit` (one undo step), then saves the document so Fast
    Refresh picks it up.
- `LocalizationService` moves to `core` (runtime calls only), with `DeviceSettingsService`, `RouterService` and
  `PreviewService` taken from `DocksideContext`.
- `HardcodedTextInspection` (PSI) is rewritten in the extension on the TS compiler API layer
  (`foundations/editor-integration.md`): find JSX text children of elements whose tag is `Text` imported from
  `react-native` (the same import resolution the accessibility diagnostics use), skip texts with fewer than 2
  letters; only in files that import an i18n library or whose nearest `package.json` lists one. The `LIBRARIES`
  list is copied into TS with a test that keeps it equal to the Kotlin list.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `l10n.scan` | request | `{ unsaved: [{ path, text }] }` → `{ root, millis, catalogs: Catalog[], unused: { [catalogId]: string[] } }` |
| `l10n.planEdit` | request | `{ catalogId, language, key, value, raw, unsaved }` → `{ file, offset, length, text }` (offsets into the text sent) |
| `l10n.onScreen` | request | `{}` → `{ matches: [{ catalogId, key, language, text }], notFound: string[] }` |
| `l10n.screenTexts` | request | `{}` → `{ texts: string[] }` |
| `l10n.setLocale` | request | `{ locale }` → `{}` (app restarts) |
| `l10n.resetLocale` | request | `{}` → `{}` |
| `l10n.untranslated` | request | `{ locale }` → `{ texts: string[] }` (restarts the app twice; long) |
| `l10n.pseudoLayout` | request | `{}` → `{ issues: A11yIssue[] }` |
| `l10n.setPseudo` | request | `{ on }` → `{}` |
| `l10n/status` | event | `{ text }` progress ("Comparing the screen in fr-FR with now (the app restarts twice)…") |

`Catalog` = `{ id, name, format: "json" \| "code" \| "apple" \| "android", source, languages: [{ code, file, line, untranslatable: string[], entries: { [key]: { value, kind: "text" \| "code", start, end, line } } }], problems: { [key]: { [language]: Problem } } }`.
Problems are computed in the daemon (`Translations.problem`) and sent, so the webview does not re-implement them.

`setLocale` / `resetLocale` may be shared with the device-settings domain (`run-debug/device-settings.md`); if that
document defines `deviceSettings.setLocale`, use it and drop these two.

**Daemon-initiated writes (MCP).** `rn_translations` writes a value without the extension asking. The daemon then
needs two requests in the other direction, from the daemon to the extension: one returning unsaved documents and
one applying edits as a `WorkspaceEdit` and saving. Their names and shapes belong in
`foundations/daemon-protocol.md` / `foundations/editor-integration.md` (proposed: `editor.unsavedDocuments`,
`editor.applyEdits`).

## VS Code surface

- A **Localization** webview view in the `dockside` container with two tabs, Screen and Translations.
- Translations tab: catalog list (left), filter select, search box, buttons Refresh / Texts on Screen / Open in
  Editor, a virtualized grid (key column + one column per language) with inline cell editing (`foundations/webview-ui.md`).
- Commands: `dockside.switchLanguage` (QuickPick of the language list, typed values allowed),
  `dockside.systemLanguage`, `dockside.findUntranslatedText`, `dockside.checkPseudoLayout`,
  `dockside.togglePseudoText`, `dockside.refreshTranslations`, `dockside.translationsOnScreen`.
- Editor: `vscode.languages.createDiagnosticCollection("dockside.l10n")`, diagnostics with
  `DiagnosticSeverity.Hint` or `Information` (JetBrains WEAK WARNING), code `dockside.hardcodedText`, for
  `typescriptreact` and `javascriptreact` documents, updated on `onDidChangeTextDocument` (debounced).
- Setting: `dockside.l10n.hardcodedText` (boolean, default true) to turn the diagnostic off (in place of the
  inspection profile).
- Open in editor: `showTextDocument(uri, { selection })` where the selection is the entry's `start` offset
  (`document.positionAt(start)`), or the language's line when the key is missing.
- Re-scan on save: a `FileSystemWatcher` on the catalog files marks the table stale and rescans (JetBrains rescans
  after its own edits and on Refresh).

## Sub-features

- [x] **Find catalogs without running the app** (done: `l10n.scan` wraps core `TranslationService`; the Translations tab lists catalogs with key counts and "N to fix"; the example gives 2 catalogs, 27 keys, 6 to fix): JSON files named by language (`locales/fr.json`,
      `locales/fr/common.json`), objects keyed by language in TS/JS (functions shown as code), iOS
      `.lproj/*.strings`, Android `values-*/strings.xml` (`translatable="false"` respected); skipped folders
      (`node_modules`, `Pods`, `build`, …).
  - core: `Translations.scan`.
  - protocol: `l10n.scan` with the unsaved texts.
  - extension: Translations tab, catalog list with key counts and "N to fix".
  - test: `TranslationsTest.kt` on `core`; contract test on `examples/expo-app/src/lab/i18n`.
- [x] **Unsaved editor text is what is read** (done: the daemon asks `editor.unsavedDocuments`; covered by the daemon test and the integration check), as in JetBrains.
  - extension: dirty `TextDocument`s sent in `unsaved`.
  - test: `@vscode/test-electron`: edit a catalog without saving, Refresh, the new value shows.
- [x] **Problems** (done: computed in the daemon, sent as `problems[key][language] = { problem, label, detail? }`; cells marked and titled in the grid): missing, empty, not in the source language, placeholders that differ (`{{name}}`, `{name}`,
      ICU, `%1$s`, `%@`), same as the source (acronyms and names left out).
  - core: `Translations.problem`, `placeholders`, `summary`.
  - extension: cell marks and the "Keys to fix" filter.
  - test: unit tests; webview test on a recorded payload.
- [x] **Unused keys** (done: `unused` per catalog, "Unused keys" filter): no string literal or property refers to them; template-built keys (`` `status.${s}` ``)
      count as used.
  - core: `Translations.usage`, `unused`.
  - extension: "Unused keys" filter.
- [x] **Filters and search across catalogs** (done: `rowsOf` in `src/l10n/l10n.ts`, unit-tested).
  - extension: webview only (filter + text match on key and values).
- [x] **Edit a value in place** (done: `l10n.setValue`; the daemon writes through `editor.applyEdits` and the extension saves the edited files; one undo step; integration-tested on `fr.json`): one undoable change, saved, indentation, quotes and trailing commas kept; a
      missing key added after the key before it in the source language (nested objects created); code values
      edited as code.
  - core: `Translations.setValue` via `l10n.planEdit`; the daemon re-scans if the text changed since the scan,
    as `TranslationService.setValue` does.
  - extension: `WorkspaceEdit.replace(uri, range(offset, offset + length), text)`, `workspace.applyEdit`, then
    `document.save()`; rescan.
  - test: `@vscode/test-electron`: write the missing French value of the example catalog, check the file's
    formatting, undo restores it.
- [x] **Open in Editor / double-click a key** (done: `dockside.l10n.open` → `l10n.open`) opens the file at the entry.
  - extension: `showTextDocument` at `positionAt(start)`.
- [x] **Texts on Screen** (done: `l10n.onScreen`; "On the screen" filter and the texts in no catalog in the status line; by hand with TranslationLab): keys of the texts the device shows now (placeholders match any text) and texts in no
      catalog.
  - core: `LocalizationService.texts`, `Translations.onScreen`.
  - protocol: `l10n.onScreen`.
  - extension: "On the screen" filter, plus a list of texts found in no catalog.
  - test: by hand with the TranslationLab preview.
- [x] **Switch Language / System Language** (done: through `deviceSettings.setLocale` / `resetLocale`): the app's own language, the app restarts.
  - core: `DeviceSettingsService.setLocale` / `resetLocale`.
  - protocol: `l10n.setLocale`, `l10n.resetLocale` (or the device-settings ones).
  - extension: commands and Screen tab buttons; status "The app now runs in fr-FR."
- [x] **Find Untranslated Text** (done: `l10n.untranslated`; progress is the webview status line, not an event; not cancellable): compares the screen in another language with now; restores the language, the
      open preview or the route.
  - core: `LocalizationService.untranslated`.
  - protocol: `l10n.untranslated` with `l10n/status` progress; cancellable.
  - extension: results list "Not translated: "…"".
- [x] **Check Layout (Pseudo)** (done: `l10n.pseudoLayout`, issues as `A11yIssueItem`; one with a source opens it): accented, 40% longer texts; cut-off, overlap and off-screen issues.
  - core: `LocalizationService.pseudoLayout`, `AccessibilityService.parse`.
  - protocol: `l10n.pseudoLayout`.
  - extension: results list; an issue with a source location opens it.
- [x] **Pseudo text left on** (done: `l10n.setPseudo`; reset when a new daemon connects, turned off on dispose) (checkbox).
  - protocol: `l10n.setPseudo`.
  - extension: toggle; turned off when the view is disposed or the app restarts.
- [x] **"Text not translated" diagnostic** (done: `src/l10n/hardcodedText.ts`, collection `dockside.l10n`, Information; the Kotlin cases ported to `test/unit/l10n.test.ts`) on literal `<Text>` strings in apps that use an i18n library.
  - extension: TS compiler API pass (`foundations/editor-integration.md`), `DiagnosticCollection`.
  - test: port `HardcodedTextInspectionTest.kt` cases to a TS unit test (same fixtures).
- [ ] **MCP `rn_translations`** (not done: belongs to [../agents/mcp.md](../agents/mcp.md); the daemon side it needs, `l10n.scan` and `l10n.setValue` with the reverse editor requests, is in place) lists problems and writes a value, through the daemon-to-extension edit request.
  - test: MCP contract test with a fake extension end that applies edits.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md) (daemon → extension requests),
  [../foundations/editor-integration.md](../foundations/editor-integration.md) (JSX text, `WorkspaceEdit`, diagnostics),
  [../foundations/webview-ui.md](../foundations/webview-ui.md) (editable grid),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/device-settings.md](../run-debug/device-settings.md) (locale),
  [../run-debug/router.md](../run-debug/router.md) (route restore),
  [../inspect/component-previews.md](../inspect/component-previews.md) (preview restore, TranslationLab),
  [../inspect/accessibility.md](../inspect/accessibility.md) (layout checks and `A11yIssue`).
- [../agents/mcp.md](../agents/mcp.md).

## Acceptance

On `examples/expo-app`:

1. Without running the app, open Localization → Translations: the lab catalog in `src/lab/i18n` is listed with its
   problems (made on purpose). Filter "Keys to fix" shows them.
2. Double-click the missing French value, type a value, Enter: `src/lab/i18n/locales/fr.json` changes with its
   formatting kept, is saved, and one Undo in the editor puts it back.
3. iOS simulator: run the app, show the TranslationLab preview, click Texts on Screen: its four keys match and the
   hard-coded text is reported in no catalog.
4. Screen tab, LocaleLab: Switch Language fr-FR, then System Language. Find Untranslated Text with fr-FR finds
   "Settings" and "Continue"; the language and the screen are restored. Check Layout (Pseudo) reports "Continue" cut
   off.
5. In a `.tsx` file of the example app that renders a literal `<Text>` string, the "Text not translated" hint appears.
6. Repeat 3 and 4 on the Android emulator.

## Settled during the work

- **No `l10n.planEdit`**: `l10n.setValue { catalogId, language, key, value, raw }` → `{ written, scan }` runs core
  `TranslationService.setValue` in the daemon, which reads unsaved text through `editor.unsavedDocuments` and writes
  through `editor.applyEdits`. The extension's `editor.applyEdits` handler now saves the edited file documents
  afterwards (JetBrains saves too, for Fast Refresh). The same path serves the MCP tool later.
- **Methods**: `l10n.scan`, `l10n.setValue`, `l10n.open`, `l10n.onScreen`, `l10n.untranslated`, `l10n.pseudoLayout`,
  `l10n.setPseudo`. The language is set with `deviceSettings.setLocale` / `resetLocale`; no `l10n.setLocale`,
  `l10n.screenTexts` or `l10n/status`. The long requests go through the extension's own connection (no 30 s
  webview timeout), and the status line is set by `L10nControl`.
- **`usesI18n` in the extension**: `hardcodedText.ts` reads the nearest `package.json` itself; no `l10n.usesI18n`
  in the daemon. Severity is `Information`. The `LIBRARIES` list has a test that keeps it equal to the Kotlin one.
- **One view, not a separate webview**: Localization is a tab of Ship, with Screen and Translations sub-tabs.
- **Grid not virtualized**: the first 1,000 rows render, with a line asking to filter for the rest. Cells are
  selected with the arrow keys; double-click, Enter or F2 edits, Enter writes, Escape or blur cancels.
- **Rescan on change**: a `FileSystemWatcher` rescans (debounced) when a scanned catalog file changes.
- **Generated types**: `L10nScan` and `L10nLanguage.untranslatable` have no Kotlin defaults, so their TS fields
  are not optional.

## Acceptance results

1. Done: Translations lists `src/lab/i18n/locales/*.json` and `src/shop/locales/*.json` ("2 catalog(s), 27 keys,
   read in 61 ms", 6 to fix), and the integration check confirms the lab problems and the "Keys to fix" filter.
2. Done by the integration check: the missing French value is written into `fr.json` with its formatting, saved,
   and one undo restores it. Unsaved catalog text is read too.
3. Done on the iPhone 17 simulator: with TranslationLab shown, Texts on Screen gave "4 key(s) on the screen
   (matched in en 4, de 1); 1 text(s) in no catalog (written in the code?): "Written in the code"".
4. Done on the iPhone 17 simulator with LocaleLab: Switch Language fr-FR ("The app now runs in fr-FR."), System
   Language ("The app follows the system's language again."); Find Untranslated Text gave "Not translated:
   "Settings"" and "Not translated: "Continue"", with LocaleLab shown again afterwards; Check Layout (Pseudo) gave
   "Text clipped: "[Çööñţîñûé·]" is cut off: … needs about 97 pt and the view … gives it 80 pt", screen restored.
5. Done by the integration check: a `.tsx` probe file with a literal `<Text>` string gets "Text not translated".
6. Not done (Android emulator).

## Gaps, risks, open questions

- **Offsets and encodings**: `Edit.offset` is a UTF-16 index into the text that was scanned (Kotlin `String`),
  which matches VS Code's `positionAt` on the same text; it must be the same text (the dirty document's
  `getText()`, or the file on disk with the same line endings). Verify with CRLF files.
- **Save after edit**: auto-saving a document the user had dirty also saves their other unsaved changes in that
  file; JetBrains does the same. Keep, but say it in the docs.
- **MCP**: `rn_translations` is left to the MCP feature; the daemon → extension requests it needs exist.
- **Save after edit** applies to every `editor.applyEdits` now, not only translations.
- **Large projects**: the JetBrains scan reads 50 catalogs and 1,658 keys each in 0.6 s; sending every dirty
  document on each scan is cheap, but the catalog payload can be several MB. Measure, and consider sending one
  catalog at a time on selection.
