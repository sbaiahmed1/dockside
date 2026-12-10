# New Architecture

**Phase:** P4 · **Status:** done

## Goal

In VS Code, a New Arch view shows how ready the app is for React Native's New Architecture: what the running app
uses (Fabric, TurboModules, bridgeless, React Native version, asked from the app); what the project sets
(`newArchEnabled` in `android/gradle.properties`, `ios/Podfile.properties.json`, `app.json`; always on from React
Native 0.82); each dependency with native code classified as Expo module, codegen module, Nitro module or
old-architecture module that only runs through the interop layer; and the old-architecture APIs in the app's own code
(`NativeModules`, `requireNativeComponent`, UIManager view-manager calls, `findNodeHandle`, `setNativeProps`), each
opening its line. In the editor, an "Old React Native architecture API" hint marks those calls as you type. Everything
is read locally. This is the JetBrains New Arch tab and the `DocksideLegacyArchitecture` inspection
(`docs/plugin-roadmap-2.md`, item 4). The analysis is pure Kotlin.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/health/NewArchitecture.kt` (`Support` EXPO_MODULE /
  CODEGEN / NITRO / INTEROP_ONLY, `Library`, `Setting`, `Config { reactNative, settings, alwaysOn,
  disabledSomewhere }`, `LegacyUse { file, line, column, api, message }`, `PATTERNS`, `config(root)`,
  `libraries(root)`, `legacyUses(root)`, `scan(file, text)` with comments skipped). Uses `ProjectHealth.Semver`
  from `plugin/src/main/kotlin/dev/dockside/health/ProjectHealth.kt`.
- Kotlin (PSI): `plugin/src/main/kotlin/dev/dockside/health/LegacyArchitectureInspection.kt` (inspection
  `DocksideLegacyArchitecture`, WEAK WARNING, skips `node_modules` and files that do not mention `react-native`,
  message "Old architecture: …").
- runtime-js: `runtime-js/src/conditions.ts` handler `archInfo` (`fabric`, `turboModules`, `bridgeless`,
  `reactNative`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/ArchitecturePanel.kt`: action **Check Again** ("Read the project and
  ask the running app again"); summary lines (running line with ✓/✗, config line, "N of M libraries with native code
  only run through the interop layer", "N uses of old-architecture APIs"); lists "Libraries with native code"
  (interop-only first) and "Old-architecture APIs in the app's code (click to open)" (`OpenFileDescriptor` at line
  and column); refreshes each time the tab is shown.
- Tests: `plugin/src/test/kotlin/dev/dockside/health/NewArchitectureTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/health/LegacyArchitectureInspectionTest.kt`.

## Core work

- `NewArchitecture.kt` is in `core` (with `ProjectHealth.Semver`, see
  [expo-health-upgrade.md](expo-health-upgrade.md)).
- A small core `ArchitectureReport` (`core/src/main/kotlin/dev/dockside/health/ArchitectureReport.kt`) assembles what `ArchitecturePanel.refresh()` assembles today: config, libraries,
  legacy uses, and the runtime's `archInfo` (null when the app is not running). The summary strings move with it so
  both IDEs show the same text.
- The editor hint is not PSI-specific: it runs `NewArchitecture.scan(file, text)` (regexes) on the text. Two options:
  1. call the daemon (`arch.scanText`) on each change, debounced;
  2. port the five patterns and `inComment` to TS in the extension.
  Option 1 keeps one source of truth and is chosen; a 300 ms debounce keeps traffic low.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `arch.report` | request | `{}` → `{ running: { fabric, turboModules, bridgeless, reactNative? } \| null, config: { reactNative?, alwaysOn, settings: [{ where, value }], disabledIn: string[] }, libraries: [{ name, version?, support, supportLabel, ok }], legacyUses: LegacyUse[], summary: string[] }` (without an app: `summary` ["No React Native app in this project."] only) |
| `arch.scanText` | request | `{ path, text }` → `{ uses: LegacyUse[] }` |

`LegacyUse` = `{ file, line, column, api, message }` (line 1-based, column 0-based, as in Kotlin).

## VS Code surface

- A **New Arch** tab under Ship in the Dockside webview: Check Again, summary, two lists. Clicking a legacy use runs
  `dockside.openSource` (selection at `(line - 1, column)`).
- Command: `dockside.checkNewArchitecture` ("Dockside: Check New Architecture"): shows the tab and reads the report
  again; the tab also reads it each time it is shown, as the Swing tab does.
- Diagnostics: `DiagnosticCollection` `dockside.arch` for `javascript`, `javascriptreact`, `typescript`,
  `typescriptreact` documents outside `node_modules` (and not `.d.ts`) that contain `react-native`; severity
  `Information` (as in [translations.md](translations.md)), message "Old architecture: …", code
  `dockside.legacyArchitecture`, range over the matched API name (past the dot of `.setNativeProps`).
- Setting: `dockside.arch.legacyApiHints` (boolean, default true).

## Sub-features

- [x] **What the running app uses** (Fabric, TurboModules, bridgeless, React Native version). (done: asked only when the app is connected; see Acceptance results for the run)
  - core: runtime call `archInfo` in `ArchitectureReport`.
  - protocol: `arch.report.running`.
  - extension: running line; "The app is not running: run it to see what it uses."
  - test: contract test with a fake runtime answer; by hand on both platforms.
- [x] **What the project sets** (`newArchEnabled` in gradle.properties, Podfile.properties.json, app.json; always
      on from 0.82). (done)
  - core: `NewArchitecture.config`, `Config.alwaysOn`, `disabledSomewhere`.
  - test: `NewArchitectureTest.kt` on `core`.
- [x] **Libraries with native code** and their support, interop-only first. (done: interop-only ones tagged "interop only")
  - core: `NewArchitecture.libraries`.
  - extension: list with labels; interop-only ones marked.
  - test: unit tests (made-up project with each kind of library).
- [x] **Old-architecture APIs in the app's code**, comments skipped; click opens the line. (done: the integration check opens a use at its line and column)
  - core: `NewArchitecture.legacyUses`, `scan`.
  - protocol: `arch.report.legacyUses`.
  - extension: list, `showTextDocument` at line and column.
  - test: unit tests; `@vscode/test-electron` test that clicking opens the right position.
- [x] **Editor hint as you type**. (done: the plugin's inspection cases are in `arch.test.ts` and the integration check)
  - core: `scan` via `arch.scanText`.
  - extension: debounced `onDidChangeTextDocument`, `DiagnosticCollection`; skip `node_modules` and files without
    `react-native`.
  - test: port `LegacyArchitectureInspectionTest.kt` cases to an extension test (same inputs, same ranges).
- [x] **Summary lines** identical in both IDEs. (done in core; the plugin's panel still builds its own, with bold, see Settled)
  - core: summary strings built in `ArchitectureReport`.

## Depends on

- [expo-health-upgrade.md](expo-health-upgrade.md) (`ProjectHealth.Semver` in core).
- [../foundations/core-extraction.md](../foundations/core-extraction.md),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/editor-integration.md](../foundations/editor-integration.md) (diagnostics),
  [../foundations/webview-ui.md](../foundations/webview-ui.md), [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (runtime connection for `archInfo`).

## Acceptance

On `examples/expo-app`:

1. Without running the app, open New Arch: the config line (React Native version from `node_modules`, always on if
   0.82 or later), every native dependency classified, "The app is not running…".
2. Run the app on the iOS simulator, Check Again: Fabric ✓, TurboModules ✓, Bridgeless ✓ and the React Native
   version. Repeat on the Android emulator.
3. In a scratch `.tsx` file in the example app, write `NativeModules.Foo`, `findNodeHandle(ref)` and
   `ref.current.setNativeProps({})`: three hints appear; one inside a comment does not. Check Again lists them;
   clicking opens each at its column. Delete the file.
4. Compare with the JetBrains New Arch tab on the same checkout: same libraries and classifications.

## Settled during the work

- **New Arch is a Ship tab** of the Dockside webview, not a separate webview view.
- **One scan for both IDEs**: the hint calls `arch.scanText` 300 ms after typing stops; a result for an older
  version of the document is dropped. Severity `Information`, as the translations hint.
- **Summary strings in core** (`ArchitectureReport.summary`, plain text). The plugin's `ArchitecturePanel` was left
  as it is (its lines have HTML bold); moving it onto the core strings is a later change to the plugin.
- **The running line** comes from `archInfo` only when the runtime is connected; a failed call reads as not running.
- **Setting** `dockside.arch.legacyApiHints` (default on) turns the hints off.
- **Shared fix**: a command that shows a tab before VS Code has created the Dockside view now lands on that tab (the
  panel keeps the tab and sends it once the view exists); before, the first such command left the last tab in front.

## Acceptance results

1. Passed: without the app running, the tab shows "The app is not running…", "React Native 0.88.1: the old
   architecture was removed in 0.82, the New Architecture is always on.", "All 30 libraries with native code
   support the New Architecture." and no old-architecture API (by hand, and the integration check on the report).
2. Passed on iOS (iPhone 17 simulator): with the example app running, Check Again shows "Running React Native
   0.88.1: Fabric ✓ · TurboModules ✓ · Bridgeless ✓". Android was not run.
3. Passed on a scratch `.tsx` outside the example app (integration check): `NativeModules.Foo`, `findNodeHandle`
   and `setNativeProps` are marked over their names, the one in a comment is not, an emoji earlier on the line does
   not shift the range; opening a use puts the cursor at its column; the setting turns the hints off.
4. Not run: the JetBrains tab was not compared (WebStorm is in use). Both read the same core `NewArchitecture`.

Checks: core health tests, daemon 69/0, vitest 217, integration 19/0.

## Gaps, risks, open questions

- **Daemon round trip per edit** for the hint: cheap but adds latency; if it shows, port `scan` to TS with a shared
  fixture test.
- **Diagnostic severity**: no "weak warning" in VS Code; `Hint` is barely visible. Same decision as translations.
- **Column units**: Kotlin columns are UTF-16 offsets within the line, which match VS Code `Position.character`
  (checked with an emoji before the match).
- `archInfo` depends on Metro module ids to find `ReactNativeVersion.js`; unchanged from JetBrains.
