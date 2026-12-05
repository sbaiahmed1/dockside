# Translations

**Phase:** P4 · **Status:** not started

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

- [ ] **Find catalogs without running the app**: JSON files named by language (`locales/fr.json`,
      `locales/fr/common.json`), objects keyed by language in TS/JS (functions shown as code), iOS
      `.lproj/*.strings`, Android `values-*/strings.xml` (`translatable="false"` respected); skipped folders
      (`node_modules`, `Pods`, `build`, …).
  - core: `Translations.scan`.
  - protocol: `l10n.scan` with the unsaved texts.
  - extension: Translations tab, catalog list with key counts and "N to fix".
  - test: `TranslationsTest.kt` on `core`; contract test on `examples/expo-app/src/lab/i18n`.
- [ ] **Unsaved editor text is what is read**, as in JetBrains.
  - extension: dirty `TextDocument`s sent in `unsaved`.
  - test: `@vscode/test-electron`: edit a catalog without saving, Refresh, the new value shows.
- [ ] **Problems**: missing, empty, not in the source language, placeholders that differ (`{{name}}`, `{name}`,
      ICU, `%1$s`, `%@`), same as the source (acronyms and names left out).
  - core: `Translations.problem`, `placeholders`, `summary`.
  - extension: cell marks and the "Keys to fix" filter.
  - test: unit tests; webview test on a recorded payload.
- [ ] **Unused keys**: no string literal or property refers to them; template-built keys (`` `status.${s}` ``)
      count as used.
  - core: `Translations.usage`, `unused`.
  - extension: "Unused keys" filter.
- [ ] **Filters and search across catalogs**.
  - extension: webview only (filter + text match on key and values).
- [ ] **Edit a value in place**: one undoable change, saved, indentation, quotes and trailing commas kept; a
      missing key added after the key before it in the source language (nested objects created); code values
      edited as code.
  - core: `Translations.setValue` via `l10n.planEdit`; the daemon re-scans if the text changed since the scan,
    as `TranslationService.setValue` does.
  - extension: `WorkspaceEdit.replace(uri, range(offset, offset + length), text)`, `workspace.applyEdit`, then
    `document.save()`; rescan.
  - test: `@vscode/test-electron`: write the missing French value of the example catalog, check the file's
    formatting, undo restores it.
- [ ] **Open in Editor / double-click a key** opens the file at the entry.
  - extension: `showTextDocument` at `positionAt(start)`.
- [ ] **Texts on Screen**: keys of the texts the device shows now (placeholders match any text) and texts in no
      catalog.
  - core: `LocalizationService.texts`, `Translations.onScreen`.
  - protocol: `l10n.onScreen`.
  - extension: "On the screen" filter, plus a list of texts found in no catalog.
  - test: by hand with the TranslationLab preview.
- [ ] **Switch Language / System Language**: the app's own language, the app restarts.
  - core: `DeviceSettingsService.setLocale` / `resetLocale`.
  - protocol: `l10n.setLocale`, `l10n.resetLocale` (or the device-settings ones).
  - extension: commands and Screen tab buttons; status "The app now runs in fr-FR."
- [ ] **Find Untranslated Text**: compares the screen in another language with now; restores the language, the
      open preview or the route.
  - core: `LocalizationService.untranslated`.
  - protocol: `l10n.untranslated` with `l10n/status` progress; cancellable.
  - extension: results list "Not translated: "…"".
- [ ] **Check Layout (Pseudo)**: accented, 40% longer texts; cut-off, overlap and off-screen issues.
  - core: `LocalizationService.pseudoLayout`, `AccessibilityService.parse`.
  - protocol: `l10n.pseudoLayout`.
  - extension: results list; an issue with a source location opens it.
- [ ] **Pseudo text left on** (checkbox).
  - protocol: `l10n.setPseudo`.
  - extension: toggle; turned off when the view is disposed or the app restarts.
- [ ] **"Text not translated" diagnostic** on literal `<Text>` strings in apps that use an i18n library.
  - extension: TS compiler API pass (`foundations/editor-integration.md`), `DiagnosticCollection`.
  - test: port `HardcodedTextInspectionTest.kt` cases to a TS unit test (same fixtures).
- [ ] **MCP `rn_translations`** lists problems and writes a value, through the daemon-to-extension edit request.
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

## Gaps, risks, open questions

- **Offsets and encodings**: `Edit.offset` is a UTF-16 index into the text that was scanned (Kotlin `String`),
  which matches VS Code's `positionAt` on the same text; it must be the same text (the dirty document's
  `getText()`, or the file on disk with the same line endings). Verify with CRLF files.
- **Save after edit**: auto-saving a document the user had dirty also saves their other unsaved changes in that
  file; JetBrains does the same. Keep, but say it in the docs.
- **Daemon → extension requests** for MCP writes are not designed yet in `foundations/daemon-protocol.md`.
- **Diagnostic severity**: VS Code has no "weak warning"; `Hint` shows only as dots. Decide between `Hint` and
  `Information`.
- **Large projects**: the JetBrains scan reads 50 catalogs and 1,658 keys each in 0.6 s; sending every dirty
  document on each scan is cheap, but the catalog payload can be several MB. Measure, and consider sending one
  catalog at a time on selection.
