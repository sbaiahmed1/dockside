# EAS

**Phase:** P4 · **Status:** done (live acceptance 4 not run: it builds and publishes on a real Expo account)

## Goal

In VS Code, an EAS view shows the Expo account the EAS CLI is logged in with, the project's recent EAS builds
(platform, profile, status, app version, date, error; opening a finished one downloads it) and its recent OTA
updates (branch, message, platform, runtime version, date), and starts a build (platform, `eas.json` profile) or
publishes an update (branch, message). Everything goes through the EAS CLI's JSON output: the project's own
`eas-cli` when installed, otherwise `npx --yes eas-cli@latest`. npx is run by its path, beside the Node
interpreter or else on the shell's PATH: an editor started from the Dock has no Node on its own PATH. Without npx,
the tab says so instead of failing. This is the JetBrains EAS tab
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
| `eas.builds` | request | `{ limit?: 15 }` → `{ ok, builds?: Build[], message? }` (limit kept to 1–100) |
| `eas.updates` | request | `{ limit?: 15 }` → `{ ok, updates?: Update[], message? }` |
| `eas.startBuild` | request | `{ platform: "ios" \| "android" \| "all", profile }` → `{ ok, builds?, message? }` (does not wait for the build; another platform or a blank profile is `INVALID_PARAMS`) |
| `eas.publishUpdate` | request | `{ branch, message }` → `{ ok, updates?, message? }` (up to 15 min; a blank branch is `INVALID_PARAMS`) |
| `eas/account` | event | `{ account: string \| null }` when `whoami` changes |

`EasBuild` = `{ id, platform, status, profile?, appVersion?, createdAt?, artifact?, error? }`;
`EasUpdate` = `{ id, group?, branch?, message?, platform?, createdAt?, runtimeVersion? }`
(`daemon/.../protocol/EasProtocol.kt`, `domains/EasDomain.kt`).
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

- [x] **Run the EAS CLI** (project's `node_modules/eas-cli/bin/run`, else `npx --yes eas-cli@latest`) with the (done: core `EasService.eas` on `Cli.run`, already in core; the daemon contract test runs a recorded CLI as `node_modules/eas-cli/bin/run`)
      telemetry and CI variables.
  - core: `EasService.eas` on the core process runner.
  - test: core unit test with a fake `eas` script on the path.
- [x] **Account** (`eas whoami`), "Not logged in" path. (done: `eas.whoami`, `eas/account`; the status line and a Log In in a Terminal button, `dockside.easLogin`)
  - core: `whoami`, `problem`.
  - protocol: `eas.whoami`, `eas/account`.
  - extension: status line; login button opens a terminal.
  - test: `EasServiceTest.kt`; by hand with the real CLI, not logged in.
- [x] **Builds list** (`build:list --json --non-interactive --limit 15`), JSON found after CLI notices. (done: `eas.builds`; rows `buildLine`, the error under the row)
  - core: `builds`, `jsonPart`, `parseBuilds`.
  - protocol: `eas.builds`.
  - extension: list rows "ios development · finished · 1.0.0 · 2026-…", errors under the row.
  - test: `EasServiceTest.kt` on recorded CLI output.
- [x] **Open / download a finished build**. (done: double-click or Enter on a row with an artifact; `dockside.easOpenBuild` opens http(s) URLs only)
  - extension: `env.openExternal(artifact)`.
- [x] **Updates list** (`update:list --all --json`), `currentPage` shape handled. (done: `eas.updates`, rows `updateLine`)
  - core: `updates`, `parseUpdates`.
  - protocol: `eas.updates`.
  - test: unit tests.
- [x] **Start Build…** (platform, profile; `--no-wait`). (done: `dockside.easStartBuild`, two QuickPicks with "Type another profile…", cancellable notification)
  - core: `startBuild`, `profiles`.
  - protocol: `eas.startBuild`, `eas.profiles`.
  - extension: QuickPicks, progress, "Started: ios 1a2b3c4d", refresh.
- [x] **Publish Update…** (branch, message). (done: `dockside.easPublishUpdate`, two input boxes, cancellable notification)
  - core: `publishUpdate`.
  - protocol: `eas.publishUpdate`.
  - extension: input boxes, progress, "Published N update(s) to preview.", refresh.
- [x] **Readable errors**: not logged in; app not linked to an EAS project ("run `npx eas-cli init`"); last lines (done: `problem` unchanged, unit-tested for each message)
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

## Settled during the work

- **Webview, not TreeView**: EAS is a Ship tab like the others (`vscode/webview/eas/EasView.tsx`), so it sits with
  Release and Bundle; the extension keeps the state (`vscode/src/eas/EasControl.ts`, posted as `view/eas`) and the
  tab sends every action as a command, because a refresh with `npx eas-cli` can outlast the page's 30 s request
  timeout.
- **`whoami` reads the first line**: eas-cli 28 prints the account name, then the email on the next line. Core took
  the last line and so showed the email; `EasService.accountOf` now takes the first line after npm and update
  notices (this fixes the JetBrains tab too).
- **Refresh order** as in the plugin: no account stops at "Not logged in…"; a failed builds list shows its reason; a
  failed updates list shows only when there are no builds; otherwise "Logged in as … · N builds · M updates".
- **Cancelling** Start Build or Publish Update sends `$/cancelRequest`, which cancels the handler and kills the CLI
  (`Cli.run` destroys the process); the tab says "Cancelled.".
- **Login**: `dockside.easLogin` opens a terminal named "EAS login" in the app folder and types
  `npx eas-cli login`.

## Acceptance results

1. Not logged in: the real CLI (eas-cli 28.2.0) with a throwaway `HOME` prints "Not logged in" and exits 1, which
   `accountOf` maps to no account (unit test); the daemon contract test covers the failure message. The
   development Mac is now logged in to Expo, so the tab itself was seen logged in; the login button's terminal
   (name, `cwd` = the app folder) is checked by the integration test.
2. Done by hand: Start Build… offers ios / android / all, then development / preview / production and "Type
   another profile…" (no `eas.json`); Publish Update… asks for the branch with "preview" filled in. Both cancelled
   before anything started.
3. Done: `DaemonTest` "eas lists builds and updates…" feeds recorded `whoami`, `build:list` (with a notice before
   the JSON), `update:list` (`currentPage`), `build --json` and a failing `update` through the daemon.
4. Not run: it would start a build and publish an update on a real Expo account. With the logged-in account and the
   unlinked example app, Refresh shows "The app is not linked to an EAS project: run `npx eas-cli init`…" (by hand
   and in the integration test).

## Gaps, risks, open questions

- **No live EAS verification** without an Expo account and a linked project (same gap as JetBrains).
- **`npx eas-cli@latest`** downloads the CLI on first use (slow, network); the progress text should say so.
- **Terminal login**: `createTerminal` + `sendText` is assumed to be enough; interactive prompts of `eas login`
  work in the integrated terminal (not verified on Windows shells).
