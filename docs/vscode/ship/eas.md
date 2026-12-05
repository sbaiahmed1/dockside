# EAS

**Phase:** P4 · **Status:** not started

## Goal

In VS Code, an EAS view shows the Expo account the EAS CLI is logged in with, the project's recent EAS builds
(platform, profile, status, app version, date, error; opening a finished one downloads it) and its recent OTA
updates (branch, message, platform, runtime version, date), and starts a build (platform, `eas.json` profile) or
publishes an update (branch, message). Everything goes through the EAS CLI's JSON output: the project's own
`eas-cli` when installed, otherwise `npx --yes eas-cli@latest`. This is the JetBrains EAS tab
(`docs/plugin-roadmap.md` §6, "EAS"). The JSON parsing is pure; process running moves to the core process runner.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/eas/EasService.kt` (`@Service`; `Build`, `Update`,
  `Result.Ok/Failed`; `whoami`, `profiles`, `builds(limit)`, `updates(limit)`, `startBuild(platform, profile)`
  with `--no-wait --json` and a 15 min timeout, `publishUpdate(branch, message)`; the private `eas(...)` runner
  uses `CapturingProcessHandler` and `NodeCommands`; environment `EXPO_NO_TELEMETRY=1`, `EAS_NO_VCS=1`, `CI=1`;
  pure companion functions `profilesOf`, `problem`, `jsonPart`, `parseBuilds`, `parseUpdates`).
- Uses: `plugin/src/main/kotlin/dev/dockside/project/NodeCommands.kt` (Node / npx resolution, script lines).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/EasPanel.kt`: actions **Refresh**, **Start Build…** (two editable
  choose dialogs: platform ios / android / all, profile from `eas.json` or development / preview / production),
  **Publish Update…** (two input dialogs: branch, default "preview"; message); builds list (double-click opens the
  artifact URL in the browser, "Double-click to download a finished build"), updates list, status line ("Not logged
  in to Expo: run `npx eas-cli login` in a terminal, then refresh.").
- Tests: `plugin/src/test/kotlin/dev/dockside/eas/EasServiceTest.kt`.

## Core work

- `EasService` moves to `core`:
  - `CapturingProcessHandler(line).runProcess(timeout)` → the core `ManagedProcess` / process runner from
    `foundations/core-extraction.md` (captures stdout and stderr, exit code, timeout, cancellation).
  - `NodeCommands(project, app)` → the core version taking the app root and the configured Node path from
    `DocksideContext` (the same change `run-debug/run.md` needs).
  - `AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project)` → the context's current app.
- Parsing and error mapping (`problem`, `jsonPart`, `parseBuilds`, `parseUpdates`, `profilesOf`) stay as they are.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `eas.whoami` | request | `{}` → `{ account: string \| null }` |
| `eas.profiles` | request | `{}` → `{ profiles: string[] }` (from `eas.json`) |
| `eas.builds` | request | `{ limit?: 15 }` → `{ ok: true, builds: Build[] } \| { ok: false, message }` |
| `eas.updates` | request | `{ limit?: 15 }` → `{ ok: true, updates: Update[] } \| { ok: false, message }` |
| `eas.startBuild` | request | `{ platform: "ios" \| "android" \| "all", profile }` → `{ ok, builds? , message? }` (does not wait for the build) |
| `eas.publishUpdate` | request | `{ branch, message }` → `{ ok, updates?, message? }` (up to 15 min) |
| `eas/account` | event | `{ account: string \| null }` when `whoami` changes |

`Build` = `{ id, platform, status, profile?, appVersion?, createdAt?, artifact?, error? }`;
`Update` = `{ id, group?, branch?, message?, platform?, createdAt?, runtimeVersion? }`.
CLI failures are not JSON-RPC errors: they come back as `ok: false` with the shortened reason, as today.

## VS Code surface

- An **EAS** webview view (or, since it is two lists and a status line, a native `TreeView` with two root nodes
  "Builds" and "Updates"; decide in `foundations/webview-ui.md`): account and status at the top, builds, updates.
- Commands: `dockside.easRefresh`, `dockside.easStartBuild`, `dockside.easPublishUpdate`,
  `dockside.easOpenBuild` (on a build item).
- Start Build: two `showQuickPick` steps (platform; profile from `eas.profiles`, with a "type another…" item since
  the JetBrains dialogs are editable). Publish Update: two `showInputBox` steps (branch, default "preview";
  message).
- Download: `vscode.env.openExternal(Uri.parse(build.artifact))` in place of `BrowserUtil.browse`.
- Long calls (`startBuild`, `publishUpdate`): `window.withProgress` in the notification area, cancellable.
- Login: the "Not logged in" status has a button that opens a VS Code terminal running `npx eas-cli login` in the
  app folder (`window.createTerminal({ cwd })` + `sendText`); JetBrains only says to run it.

## Sub-features

- [ ] **Run the EAS CLI** (project's `node_modules/eas-cli/bin/run`, else `npx --yes eas-cli@latest`) with the
      telemetry and CI variables.
  - core: `EasService.eas` on the core process runner.
  - test: core unit test with a fake `eas` script on the path.
- [ ] **Account** (`eas whoami`), "Not logged in" path.
  - core: `whoami`, `problem`.
  - protocol: `eas.whoami`, `eas/account`.
  - extension: status line; login button opens a terminal.
  - test: `EasServiceTest.kt`; by hand with the real CLI, not logged in.
- [ ] **Builds list** (`build:list --json --non-interactive --limit 15`), JSON found after CLI notices.
  - core: `builds`, `jsonPart`, `parseBuilds`.
  - protocol: `eas.builds`.
  - extension: list rows "ios development · finished · 1.0.0 · 2026-…", errors under the row.
  - test: `EasServiceTest.kt` on recorded CLI output.
- [ ] **Open / download a finished build**.
  - extension: `env.openExternal(artifact)`.
- [ ] **Updates list** (`update:list --all --json`), `currentPage` shape handled.
  - core: `updates`, `parseUpdates`.
  - protocol: `eas.updates`.
  - test: unit tests.
- [ ] **Start Build…** (platform, profile; `--no-wait`).
  - core: `startBuild`, `profiles`.
  - protocol: `eas.startBuild`, `eas.profiles`.
  - extension: QuickPicks, progress, "Started: ios 1a2b3c4d", refresh.
- [ ] **Publish Update…** (branch, message).
  - core: `publishUpdate`.
  - protocol: `eas.publishUpdate`.
  - extension: input boxes, progress, "Published N update(s) to preview.", refresh.
- [ ] **Readable errors**: not logged in; app not linked to an EAS project ("run `npx eas-cli init`"); last lines
      of the CLI's output otherwise.
  - core: `problem`.
  - test: unit tests for each message.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (process runner, `NodeCommands` in core).
- [../run-debug/run.md](../run-debug/run.md) (current app, Node path).
- [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md) (long requests, cancellation),
  [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md), [../foundations/testing.md](../foundations/testing.md).

## Acceptance

`examples/expo-app` has no `eas.json` and is not linked to an EAS project, and the development Mac is not logged in
to Expo, so the JetBrains feature was verified on parsing and the not-logged-in path only. Same here:

1. Open EAS on `examples/expo-app`: "Not logged in to Expo…" with the login button; the button opens a terminal in
   `examples/expo-app` running `npx eas-cli login`.
2. Start Build… offers ios / android / all and, with no `eas.json`, development / preview / production.
3. Contract tests feed recorded `build:list`, `update:list`, `build --json` and `update --json` outputs through the
   daemon and check the lists the view shows.
4. With an Expo account and a linked copy of the example app (`npx eas-cli login`, `npx eas-cli init`,
   `eas build:configure`): Refresh lists builds and updates; Start Build (android, preview) returns the new build's
   id; Publish Update to "preview" lists the update; double-click a finished build opens its URL. Done only when an
   account is available, and noted in the status.

No device is involved; the iOS simulator and Android emulator are not needed except to install a downloaded build.

## Gaps, risks, open questions

- **No live EAS verification** without an Expo account and a linked project (same gap as JetBrains).
- **`npx eas-cli@latest`** downloads the CLI on first use (slow, network); the progress text should say so.
- **TreeView vs webview**: a native `TreeView` fits two lists better and needs no webview; decide with the webview
  kit owners.
- **Terminal login**: `createTerminal` + `sendText` is assumed to be enough; interactive prompts of `eas login`
  work in the integrated terminal (not verified on Windows shells).
