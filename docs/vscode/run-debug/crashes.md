# Crashes

**Phase:** P2 · **Status:** not started

## Goal

A Crashes view in VS Code lists the app's native crashes on the selected device: iOS crash reports (`.ips` files the
simulator writes on the Mac) and Android Java and native crashes (the system's dropbox). Each crash shows its title
(signal or exception class), reason and the crashing thread, with frames in the project's own files highlighted and
opening the file at the line. When the app stops answering after a launch, a notification announces the new crash
with a *Show Crash* button. Parsing is pure Kotlin in `CrashService`; the only IDE-bound part, finding a Java frame's
file through `FilenameIndex`, is replaced by a workspace file search.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/crash/CrashService.kt` (`Crash { id, time, platform, title, reason,
  frames, raw }`, `Frame { text, file, line, ours }`; `refresh()` returns crashes not seen before; `iosCrashes` reads
  `~/Library/Logs/DiagnosticReports/*.ips` (newest 200) and `parseIps` keeps those of the bundle id on that
  simulator; `androidCrashes` runs `dumpsys dropbox --print data_app_crash` and `data_app_native_crash` (one tag per
  call) and `parseDropbox`; `linkJava` finds `at com.x.Y.m(Y.kt:12)` frames in the project through `FilenameIndex`;
  on `BridgeState` going from connected to disconnected while launched, waits 5 s, refreshes and `announce`s the
  first crash newer than the launch).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/CrashesPanel.kt` (actions *Refresh*, *Copy Report*; crash list with
  "No crash of the app on this device"; frame list, project frames in normal text, others greyed, double-click
  opens the file).
- Tests today: `plugin/src/test/kotlin/dev/dockside/crash/CrashParsingTest.kt`.

## Core work

- `CrashService` loses `@Service`; `parseIps` and `parseDropbox` move unchanged.
- `linkJava` uses IntelliJ's `FilenameIndex`. In core it becomes a `SourceLocator` interface (`find(fileName,
  packagePath): String?`). The daemon's default implementation walks the app's `android/` and `node_modules/*/android/`
  folders once and caches names; the extension can also answer through `vscode.workspace.findFiles` if that is
  faster (decide when implementing).
- `announce` becomes the `crash/new` event; the notification is shown by the extension.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `crash.list` | request | `{ refresh?: boolean }` → `{ crashes: Crash[] }` (newest first) |
| `crash.report` | request | `{ id: string }` → `{ raw: string }` |
| `crash/new` | event | `{ crash: Crash, appName: string }` |
| `crash/changed` | event | `{ crashes: Crash[] }` |

`Crash` is `{ id, time (ISO), platform, title, reason, frames: { text, file, line, ours }[] }` (`raw` only through
`crash.report`).

## VS Code surface

- Webview view `dockside.crashes` (panel area): toolbar *Refresh*, *Copy Report*; list of crashes (time, title,
  reason); frames of the selected crash, project frames emphasised, click opens `file:line`.
- Alternative for P2 if the webview kit is not ready: a `TreeView` (crashes → frames) with `command` on frame items;
  the tree fits this data well.
- Notification: `vscode.window.showErrorMessage("<app> crashed", { detail }, "Show Crash")` → reveals the view and
  selects the crash.
- Commands: `dockside.showCrashes`, `dockside.refreshCrashes`, `dockside.copyCrashReport`.

## Sub-features

- [ ] **iOS crash reports**: `.ips` of the app's bundle id on the selected simulator, crashing thread frames, project
  frames linked.
  - core: `iosCrashes`, `parseIps` unchanged.
  - protocol: `crash.list`.
  - extension: list and frames.
  - test: `CrashParsingTest` on `core`.
- [ ] **Android Java and native crashes**: dropbox `data_app_crash` and `data_app_native_crash` of the package.
  - core: `androidCrashes`, `parseDropbox` unchanged.
  - protocol: `crash.list`.
  - extension: same view.
  - test: `CrashParsingTest`.
- [ ] **Crashing thread and project frames → editor**: frames under the app root (not `node_modules`) are "ours" and
  open at their line; Java frames found by file name and package.
  - core: `SourceLocator` replacing `FilenameIndex`.
  - protocol: `Frame.file`, `Frame.line`.
  - extension: `showTextDocument` at the line.
  - test: unit test of the default `SourceLocator` with a fixture tree.
- [ ] **Crash notification**: the app stopped answering after a launch → a new crash is announced.
  - core: the `BridgeState` watcher in `CrashService` unchanged.
  - protocol: `crash/new`.
  - extension: error notification with *Show Crash*.
  - test: contract test with a fake bridge disconnecting and a fixture `.ips`.
- [ ] **Copy Report, Refresh**.
  - core: `refresh`.
  - protocol: `crash.list { refresh: true }`, `crash.report`.
  - extension: clipboard.
  - test: manual.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md), [foundations/editor-integration.md](../foundations/editor-integration.md).
- [run.md](run.md) (`launchedAt`, identity), [device.md](device.md).

## Acceptance

`examples/expo-app/src/app/shop/crash.tsx` throws a JavaScript render error, which is a Logs entry, not a native
crash. A native crash is made by hand for this check:

1. iOS simulator: Run App, then in a terminal find the app's process (simulator apps are Mac processes:
   `pgrep -fl <executable name>`) and `kill -SEGV <pid>`. Within
   about 5 s VS Code shows "<app> crashed — SIGSEGV" with *Show Crash*; the view lists it with the crashing thread.
2. *Copy Report* copies the `.ips` text.
3. Android emulator: Run App, `adb shell am crash dev.dockside.examples.expoapp`; *Refresh* lists a Java crash with
   its exception and frames; a frame in the app's `android/` sources opens at its line.
4. Run App again with no crash: the list keeps the earlier crashes, no notification.

## Gaps, risks, open questions

- The manual crash recipes (`kill -SEGV` on the simulator app's Mac process, `am crash`) are to be checked: whether the
  simulator writes an `.ips` for a signal sent this way and whether `am crash` lands in dropbox as `data_app_crash`.
- Physical iPhones: crash logs need `devicectl` (`device info files` or the sysdiagnose path); not supported today
  either.
- `FilenameIndex` covered all project roots; the replacement must cover multi-root workspaces.
