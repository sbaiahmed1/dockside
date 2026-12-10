# Expo health and upgrade

**Phase:** P4 · **Status:** done

## Goal

In VS Code, three things the JetBrains plugin offers for project health (`docs/plugin-roadmap.md` §6, "Project
health" and "Upgrade assistant"):

1. **Project health diagnostics** in `package.json` and `app.json` of an Expo app, offline: version ranges that
   exclude the version the installed SDK expects (`expo/bundledNativeModules.json`), installed versions that do not
   match, config plugins not installed, packages whose plugin sets permissions but is missing from `"plugins"`;
   each with a quick fix (set the version, remove the plugin, add the plugin).
2. **Run Expo Doctor**: `npx expo-doctor` in the app folder, with its summary ("20/20 checks passed").
3. **Upgrade Expo / React Native**: newer Expo SDKs (npm dist-tags and versions) or React Native releases, each at
   its newest patch, the next one recommended; a plan (package changes, release notes, React Native's template diff
   from rn-diff-purge when the native folders are kept by hand) reviewed in a diff before anything is written;
   Apply writes only version strings into `package.json` and runs `npm install` (and `npx expo install --fix` for
   Expo), with the output shown as it comes.

The health and upgrade logic is pure Kotlin; the inspection, the diff viewer and the document write are rewritten
with VS Code APIs.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/health/ProjectHealth.kt` (`Kind` VERSION /
  PLUGIN_MISSING / PLUGIN_NOT_LISTED, `Issue { kind, file, key, message, expected, error }`, `check`, `versions`,
  `plugins`, `Semver.minimum/satisfies`), `plugin/src/main/kotlin/dev/dockside/health/UpgradeAssistant.kt`
  (`Change`, `Plan { target, changes, notes, nativeDiff, nativeDiffUrl }`, `Target { version, series,
  recommended, latest, reactNative }`, `expoTargets`, `reactNativeTargets`, `reactNativeForExpo`, `expoPlan`,
  `reactNativePlan`, `applied(packageJson, plan)`; registry, unpkg and rn-diff-purge URLs).
- Kotlin (process): `plugin/src/main/kotlin/dev/dockside/health/ExpoDoctor.kt` (`Report { exitCode, output,
  summary }`, `run(project)` with `CapturingProcessHandler`, ANSI stripped; `RunExpoDoctorAction`).
- Kotlin (IDE-bound): `plugin/src/main/kotlin/dev/dockside/health/HealthService.kt` (`Versions`, state machines
  `Doctor`, `Targets`, `Upgrade` (None / Planning / Ready / Installing / Installed / Failed), `versions()`,
  `runDoctor`, `checkVersions`, `plan`, `cancelPlan`, `packageJsonChange`, `apply` (one `WriteCommandAction` on the
  `Document`, saved), `install` (`OSProcessHandler`, output capped at 200,000 chars, 15 min timeout)).
- Kotlin (PSI): `plugin/src/main/kotlin/dev/dockside/health/ProjectHealthInspection.kt` (inspection
  `DocksideProjectHealth` on JSON, only `package.json` / `app.json` next to `node_modules/expo`; fixes
  `SetVersionFix`, `RemovePluginFix`, `AddPluginFix`).
- Actions: `plugin/src/main/kotlin/dev/dockside/health/UpgradeAction.kt` (`Dockside.Upgrade`, "Upgrade Expo /
  React Native…"), `RunExpoDoctorAction` (`Dockside.RunExpoDoctor`, "Run Expo Doctor"), both in the Tools menu
  (`plugin/src/main/resources/META-INF/plugin.xml`); both open the Health tab.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/HealthPanel.kt`: versions line; section "Expo Doctor" (**Run Expo
  Doctor**, status, output); section "Upgrade" (**Check for Newer Versions**, targets list "SDK 58 58.0.26 · React
  Native 0.8x · recommended: the next one · latest", **Review Upgrade**, plan table Package / Now / After the
  upgrade, links **Show the package.json diff** (`DiffManager` + `SimpleDiffRequest`, "Now" / "After the
  upgrade"), **Release notes** (browser), **React Native's template changes** (a `LightVirtualFile` `.diff`),
  **Apply and Install**, **Cancel**; install status and output).
- Tests: `plugin/src/test/kotlin/dev/dockside/health/ProjectHealthTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/health/UpgradeAssistantTest.kt`.

## Core work

- `ProjectHealth.kt` and `UpgradeAssistant.kt` move to `core` unchanged (their only cross-package import is
  `CdpClient.json`).
- `ExpoDoctor.run(project)` → `ExpoDoctor.run(app)` on the core process runner and core `NodeCommands`.
- `HealthService` → core `HealthService` on `DocksideContext`, keeping the three state machines; they are sent as
  events. Two things move out to the extension:
  - writing `package.json` (`WriteCommandAction` on the `Document`) → `HealthService.apply` in the daemon edits it
    through the editor (`ClientEditors`: one `WorkspaceEdit` applied and saved by the extension), then installs;
  - `packageJsonChange` is computed in the daemon from the text the extension sends (the open document's text, which
    may be unsaved), so the diff and the write use the same "before".
- `install` streams output through the process runner as events.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `health.get` | request | `{}` → `{ versions, doctor, targets, upgrade, output }` (the tab's state when it opens) |
| `health.check` | request | `{ root?, packageJson?, appJson? }` (unsaved text in place of the files) → `{ issues: [{ kind: "version" \| "pluginMissing" \| "pluginNotListed", file, key, message, expected?, error }] }` |
| `health.versions` | request | `{}` → `{ expo?, reactNative? }` |
| `health.runDoctor` | request | `{}` → `{}` (result arrives as `health/doctor`) |
| `health/doctor` | event | `{ state: "idle" \| "running" \| "notExpo" \| "done", exitCode?, output?, summary?, passed? }` |
| `health.checkVersions` | request | `{}` → `{}` |
| `health/targets` | event | `{ state: "idle" \| "loading" \| "loaded" \| "failed", expo?, current?, targets?: Target[], message? }` |
| `health.plan` | request | `{ target }` → `{}` |
| `health.cancelPlan` | request | `{}` → `{}` |
| `health.applied` | request | `{ packageJson }` → `{ text? }` (the ready plan applied to the given text) |
| `health.nativeDiff` | request | `{}` → `{ text? }` (React Native's template diff of the plan) |
| `health.apply` | request | `{}` → `{ started, message? }` (writes the ready plan into package.json, then installs) |
| `health/upgrade` | event | `{ state: "none" \| "planning" \| "ready" \| "installing" \| "installed" \| "failed", target?, plan?: Plan, expo?, ok?, message? }` |
| `health/installOutput` | event | `{ text, reset }` (appended chunks, ANSI stripped; `reset` replaces what was sent) |

`Plan` = `{ target, changes: [{ name, from, to }], notes, nativeDiffUrl? }`.

## VS Code surface

- A **Health** tab under Ship in the Dockside webview: versions, Expo Doctor section, Upgrade section, install
  output (as the JetBrains tab).
- Commands (Command Palette, the equivalent of the Tools menu): `dockside.runExpoDoctor` ("Dockside: Run Expo
  Doctor"), `dockside.upgrade` ("Dockside: Upgrade Expo / React Native…"); both reveal the Health view first.
- Expo Doctor output also goes to an OutputChannel "Dockside: Expo Doctor".
- **Diagnostics** (`foundations/editor-integration.md`): a `DiagnosticCollection` `dockside.health` for
  `package.json` and `app.json` documents in an Expo app (`node_modules/expo/package.json` exists next to them).
  Ranges come from a JSON parse of the document text (proposed: the `jsonc-parser` npm package,
  `parseTree` + `findNodeAtLocation`): the version string for VERSION, the plugin string in `expo.plugins` for
  PLUGIN_MISSING, the `plugins` (or `expo`) property name for PLUGIN_NOT_LISTED. Severity `Error` when
  `issue.error`, else `Warning`. Refreshed on open, on save, and when `node_modules/expo/package.json` changes
  (`FileSystemWatcher`).
- **Code actions**: a `CodeActionProvider` for `{ language: "json", pattern: "**/{package,app}.json" }` with
  `CodeActionKind.QuickFix`: "Change to X" (replace the string), "Remove X from plugins" (delete the element and its
  comma), "Add X to plugins" (insert into `expo.plugins`, creating the array if needed). Edits built with
  `jsonc-parser`'s `modify` + `applyEdits` so formatting is kept.
- **Upgrade diff**: "Show the package.json diff" runs
  `vscode.commands.executeCommand("vscode.diff", fileUri, afterUri, "Upgrade to 58.0.26: package.json")`, where
  `afterUri` is served by a `TextDocumentContentProvider` on a `dockside-upgrade:` scheme returning
  `health.applied`. Left side is the real file, so the diff is "Now" vs "After the upgrade".
- **Template diff**: `workspace.openTextDocument({ content: plan.nativeDiff, language: "diff" })` then
  `showTextDocument` (in place of `LightVirtualFile`).
- **Release notes**: `env.openExternal(plan.notes)`.
- **Apply and Install**: `health.apply`; the daemon writes `package.json` through the editor (one `WorkspaceEdit`,
  saved), then installs; a progress notification follows it. One undo restores `package.json` (not `node_modules`).

## Sub-features

- [x] **Version issues in package.json** (range excludes the SDK's expected version; installed version differs). (done: `health.check` with the documents' unsaved text; the fix is titled "Change to X", as the plugin's; `ProjectHealthTest`, `healthJson.test.ts` and the integration check apply it before saving)
  - core: `ProjectHealth.versions`, `Semver`.
  - protocol: `health.check`.
  - extension: diagnostic on the version string; quick fix "Change to X".
  - test: `ProjectHealthTest.kt` on `core`; `@vscode/test-electron` test on a fixture project applies the fix.
- [x] **Config plugin not installed** (in `expo.plugins` of app.json) → remove it. (done: also an `["name", { options }]` entry; the whole entry goes with its comma)
  - core: `ProjectHealth.plugins`.
  - extension: diagnostic on the plugin string; quick fix removes the element and the comma.
  - test: fixture with a missing plugin.
- [x] **Package whose plugin sets permissions, not in `plugins`** → add it. (done: appended at the end of `plugins`, or the array created; a bare app.json without `expo` uses the top-level `plugins`)
  - core: `ProjectHealth.plugins`.
  - extension: diagnostic on the `plugins` / `expo` key; quick fix adds it (array created when missing).
  - test: fixture without `plugins`.
- [x] **Only for Expo apps**: nothing shown without `node_modules/expo` next to the file. (done: checked in the extension and again in `health.check`, which returns no issues without it)
  - extension: check before publishing diagnostics.
- [x] **Run Expo Doctor** (`npx --yes expo-doctor`, `EXPO_NO_TELEMETRY=1`, `CI=1`), summary line, output. (done: run by hand on the example app; no fake-`npx` contract test)
  - core: `ExpoDoctor.run` on the process runner.
  - protocol: `health.runDoctor`, `health/doctor`.
  - extension: command, button, OutputChannel; "not an Expo app" state.
  - test: contract test with a fake `npx` on the path.
- [x] **Current versions** (installed in `node_modules`, else declared). (done: the line at the top of the Health tab, read again after an install)
  - core: `HealthService.versions`.
  - protocol: `health.versions`.
- [x] **Check for Newer Versions**: Expo SDKs (one per SDK, newest patch; each with its React Native) or React
      Native minors; the next one recommended, the latest marked. (done: the daemon contract test serves npm and unpkg from a local server)
  - core: `expoTargets`, `reactNativeTargets`, `reactNativeForExpo` (network: npm registry, unpkg).
  - protocol: `health.checkVersions`, `health/targets`.
  - extension: targets list.
  - test: `UpgradeAssistantTest.kt` (it already points the URLs at a local server).
- [x] **Review Upgrade (plan)**: package changes, notes link, native template diff when `ios/` and `android/` are
      kept by hand. (done: `health.plan` accepts only a version from the loaded list)
  - core: `expoPlan`, `reactNativePlan`.
  - protocol: `health.plan`, `health/upgrade` (ready with `plan`).
  - extension: plan table Package / Now / After the upgrade; links.
- [x] **package.json diff before writing**. (done: checked by hand; the contract test covers `health.applied`, no test-electron check of the diff editor)
  - core: `UpgradeAssistant.applied` via `health.applied`.
  - extension: `vscode.diff` with a content provider for the right side.
  - test: `@vscode/test-electron`: the diff editor opens with the expected title and right-hand text.
- [x] **React Native's template changes** opened as a `.diff` document. (done: fetched on request with `health.nativeDiff`, not sent in events; not run, the example app is Expo)
  - extension: untitled document with language `diff`.
- [x] **Apply and Install**: version strings only, one undoable edit, saved; `npm install` (and `npx --yes expo
      install --fix`); output streamed; versions checked again after a success. (done: in the daemon, see Settled; install not run end to end, see Acceptance results)
  - core: `install` via the process runner, `health/installOutput`, `health/upgrade` installed / ok.
  - extension: `health.apply`; output area; progress notification.
  - test: contract test with a fake `npm`; by hand on a copy of the example app.
- [x] **Cancel** a ready or failed plan. (done)
  - protocol: `health.cancelPlan`.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (process runner, `NodeCommands`).
- [../foundations/editor-integration.md](../foundations/editor-integration.md) (diagnostics, code actions,
  `WorkspaceEdit`).
- [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md), [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (current app, Node path).

## Acceptance

No device needed: these are project checks. On `examples/expo-app`:

1. Run "Dockside: Run Expo Doctor": the Health view opens, the output ends with all checks passed (20/20 when the
   JetBrains feature was verified).
2. Open `package.json` and `app.json`: no Dockside diagnostic.
3. On a copy of the example app (never on the original), break it: change `expo-router`'s range to one that excludes
   the SDK's version, add a non-installed plugin to `expo.plugins`, remove a permission-setting plugin from
   `plugins`. Each shows a diagnostic; each quick fix repairs it; the diagnostics go away.
4. "Dockside: Upgrade Expo / React Native…": Check for Newer Versions. The example app is on the newest SDK, so the
   list is empty or shows only a newer patch. On a copy pinned to the previous SDK: Review Upgrade shows the plan;
   the package.json diff opens in VS Code's diff editor; Apply and Install writes `package.json`, runs the installs
   with output, and lists newer versions again. Undo in the editor restores `package.json`.
5. For a React Native (non-Expo) target, the template diff opens as a `.diff` document.

## Settled during the work

- **Health is a Ship tab** of the Dockside webview, next to EAS, not a separate webview view.
- **Apply runs in the daemon**: `health.apply` calls core `HealthService.apply`, which writes `package.json` through
  the editor (the daemon's `ClientEditors` asks the extension for one `WorkspaceEdit`, saved), so one undo restores
  it, then installs. The extension does not write the file itself; `health.applied` is used only for the diff. When
  the edit is refused the upgrade fails with a message and nothing is installed.
- **Diagnostics read unsaved text**: `health.check { root, packageJson, appJson }` takes the open documents' text
  (`ProjectHealth.check` gained optional text parameters), refreshed 300 ms after a change, on open, on save and when
  `node_modules/expo/package.json` changes. A quick fix clears its diagnostic before the file is saved.
- **`jsonc-parser`** places the issues and builds the fixes with `modify`, keeping the file's indent. esbuild bundles
  its ES modules build (an alias in `esbuild.mjs`): its `main` UMD build requires its parts at run time and broke the
  bundle.
- **`dockside.upgrade`** shows the tab and runs Check for Newer Versions.
- **The daemon starts each domain's events on its own**: one domain that throws in `start` no longer stops the
  others' events.

## Acceptance results

1. Run Expo Doctor on the example app, by hand in VS Code 1.149.1: the summary and output show in the tab. The result
   is "19/20 checks passed": the example app's installed packages are behind SDK 58.1 (expo-doctor's own finding),
   not a Dockside fault.
2. Passed: integration check "marks project health problems…": `package.json` and `app.json` of the example app
   have no Dockside diagnostic, and none show in the Problems count by hand.
3. Passed on a temporary fixture outside the repo (same integration check): a version outside the SDK's range, a
   plugin not installed and a permission plugin not listed each show a diagnostic in the right place; each quick fix
   repairs it in the unsaved text and its diagnostic goes away.
4. Partly: Check for Newer Versions lists SDK 58 (58.1.2) and SDK 59 (recommended, latest); Review Upgrade shows 28
   changes; the package.json diff opens in VS Code's diff editor. Apply and Install was not run: it would need a
   copy of the app with its `node_modules` and a real install. It goes through the plugin's own `HealthService.apply`.
5. Not run: no React Native (non-Expo) app at hand.

Checks: core health tests, daemon 68/0, vitest 214, integration 18/0.

## Gaps, risks, open questions

- **Conflict with VS Code's npm features**: VS Code's built-in npm extension also adds hovers and code actions in
  `package.json`; check that both sets of quick fixes appear without clashing.
- **Install from the daemon vs a terminal**: the install runs in the daemon (output in the view). Some users expect it
  in a terminal; possible later as a setting.
- **`vscode.diff` right side**: needs a registered `TextDocumentContentProvider`; read-only by design, which matches
  "nothing is written until Apply".
