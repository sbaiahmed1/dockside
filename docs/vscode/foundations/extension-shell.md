# Extension shell

**Phase:** P0 · **Status:** done

## Goal

The VS Code extension's frame: it activates in a React Native or Expo workspace, finds the app, starts and
watches the daemon, and gives Dockside its place in the window (one Dockside panel beside the editor, status
bar items, commands). Every feature document plugs into this shell. In the JetBrains plugin the same role is played by
`plugin.xml`, the tool window factory and the project services the IDE creates on demand.

## JetBrains reference

- `plugin/src/main/resources/META-INF/plugin.xml`: the `Dockside` tool window on the right
  (`dev.dockside.ui.DocksideToolWindowFactory`), the `Dockside` notification group, the settings page, the
  startup activities (`DataFolderMigration`, `DocksideMcpServer$Startup`), and three actions in the Tools
  menu: `Dockside.ConnectClaude`, `Dockside.RunExpoDoctor`, `Dockside.Upgrade`.
- `plugin/src/main/kotlin/dev/dockside/ui/DocksideToolWindowFactory.kt`: the device on one side and the tools
  beside it in four groups, each in a fixed order:
  - Inspect: Styles, Components, Accessibility, Previews, Design, Animations;
  - Data: Timeline, Logs, Network, State, Storage, Crashes, Performance, App;
  - Output: Metro, Build, Native Logs (consoles on the process handlers);
  - Ship: Release, Bundle, EAS, Health, New Arch, Localization, Push & Links.
- `plugin/src/main/kotlin/dev/dockside/ui/ToolTabs.kt`: lazy tabs, the last group and tab remembered.
- `plugin/src/main/kotlin/dev/dockside/project/RnProject.kt`: `RnProjectDetector` finds the app in the
  configured folder, the project folder, or a child or grandchild folder (skipping `node_modules`, `.git`,
  `ios`, `android`, `build`, `.idea` and hidden folders), from a `package.json` that depends on
  `react-native`.
- `plugin/src/main/kotlin/dev/dockside/DataFolderMigration.kt`: renames `.tandem` to `.dockside` once.

## Core work

Nothing new in `core`. The daemon needs:

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `daemon.hello` | request | `{ protocol, client, root, settings, os }` → `{ protocol, daemonVersion, capabilities, frames, runtimePort, mcpPort, problems }` |
| `daemon.shutdown` | request | `{}` → `{}` |
| `project.detect` | request | `{ root }` → `{ app: { root, kind, reactNativeVersion, expoVersion, hasIosDir, hasAndroidDir, devClient } \| null }` |
| `editor.showTab` | request (daemon → extension) | `{ tab }` → `{}` |
| `editor.notify` | request (daemon → extension) | `{ level, title, text, actions: [{ id, label }] }` → `{ action? }` |

## VS Code surface

### `package.json` contributions

- `engines.vscode`: `^1.106.0`, the first release that takes `viewsContainers.secondarySidebar` (the panel's
  place; checked in VS Code 1.149's workbench, the Context7 docs still list only `activitybar` and `panel`).
- `activationEvents`: `workspaceContains:package.json` (verified with Context7: `workspaceContains:<glob>`),
  then the extension checks for `react-native` itself, as `RnProjectDetector` does.
- One views container, `dockside` ("Dockside", `media/dockside.svg`), in the **Secondary Side Bar**
  (`viewsContainers.secondarySidebar`), holding one webview view, `dockside.panel`. It is docked on the right of
  the window as the JetBrains tool window is, next to Chat; it never takes an editor column, and closing it
  hides the bar (⌥⌘B, *Show Dockside* or the device status item brings it back). The view is listed when there
  is an app, or a `dockside.app.root` setting that points at none (context key `dockside.showPanel`). It is
  registered with `retainContextWhenHidden` and holds:
  - the device: picker, app toolbar (Run, Rebuild and Run, Stop, Reload, Dev Menu, Shut Down), screen
    toolbar (Home, Back, App Switcher, rotate, lock), the route bar, the screen, and a status line;
  - the four groups Inspect, Data, Output, Ship, each with its tools as tabs, in the order of
    `DocksideToolWindowFactory`. Output holds Metro, Build and Native Logs, as in WebStorm;
  - a divider between them. At 640 px and wider the tools sit right of the device (42 % device by default, as
    in WebStorm, e.g. with the bar maximized); narrower, as in a side bar of the default width, the tools go under
    the device (55 % device). Each layout keeps its own divider position in the page state; double-click resets.
  The view comes to the front by itself the first time a workspace activates; after that VS Code keeps the bar
  as the developer left it. Activation event `onView:dockside.panel`.
- `commands` (all `dockside.<verb>`), with `"category": "Dockside"`:
  `dockside.run`, `dockside.rebuildAndRun`, `dockside.stop`, `dockside.reload`, `dockside.openDevMenu`,
  `dockside.selectDevice`, `dockside.selectFlavor`, `dockside.showDevice`, `dockside.showTool` (argument: tab
  name), `dockside.restartDaemon`, `dockside.showDaemonLog`, `dockside.openSettings`, `dockside.connectClaude`,
  `dockside.runExpoDoctor`, `dockside.upgrade`. Feature documents add the rest (about 160 commands in all).
- `menus`: `commandPalette` entries with `when` clauses on the context keys; `explorer/context`,
  `webview/context` and `editor/title` entries from features. No `view/title` buttons: the panel's own toolbar
  has Run, Stop, Reload and the device settings.
- `keybindings`: `dockside.inspect.toggle` (Cmd/Ctrl+Alt+I).
- `configuration`: see [settings.md](settings.md).

### Status bar

| Item | Text | Click |
|---|---|---|
| Device | `$(device-mobile) iPhone 17 Pro` or "No device" (`status.ts`) | `dockside.showDevice` |
| Flavour | `$(layers) staging` (hidden when the app has no flavours; `Flavors.ts`) | `dockside.selectFlavor` |
| Run | `$(play) Run`, spinning while working, error when failed (`RunStatusItem.ts`); Metro's port and state in the tooltip | see [run.md](../run-debug/run.md) |
| Bundler | `$(server-process) Metro :8081`, spinning while starting, warning when failed; hidden while no Metro runs (`metroItem.ts`). WebStorm has the same item, a status bar widget (`plugin/.../ui/MetroStatusWidget.kt`) that opens the Metro tab | `dockside.showMetroOutput` |

Features add network, inspector follow, recording, test recording and test run items.

### Context keys

`dockside.hasApp`, `dockside.daemonRunning`, `dockside.appConnected`, `dockside.platform` (`ios` or
`android`), and keys added by features (`dockside.deviceRunning`, `dockside.hasDevice`, `dockside.isRunning`,
`dockside.isLaunched`, `dockside.hasFlavors`, `dockside.mirroring`, …), used in `when` clauses of commands and
menus.

## Sub-features

- [x] **Scaffold**: `vscode/` package with TypeScript, esbuild, the `package.json` above. ESLint is not
  set up yet (none of the repository's npm packages uses it); `npm run typecheck` runs on both bundles.
  - core: none.
  - protocol: none.
  - extension: `src/extension.ts` with `activate` / `deactivate`; build in
    [build-ci-release.md](build-ci-release.md).
  - test: the extension activates in the test host on `examples/expo-app` ([testing.md](testing.md)).
- [x] **App detection**: the rules of `RnProjectDetector` in TypeScript, for each workspace folder, honouring
  `dockside.app.root`.
  - core: `project.detect` stays the reference; the extension's copy is only for activation and context keys.
  - protocol: `project.detect` to confirm once the daemon runs.
  - extension: sets `dockside.hasApp`; a multi-root workspace gets one entry per app.
  - test: fixtures for an app at the root, one level down, two levels down, and none.
- [x] **Daemon lifecycle**: start, handshake, restart, stop. Restarts after 1, 3 and 9 s; a daemon that ran a
  minute counts as healthy again. Exit code 3 (protocol mismatch) is not retried. For development the
  settings `dockside.daemon.path` and `dockside.daemon.javaHome` (new) pick the launcher and the JDK.
  - core: none.
  - protocol: `daemon.hello`, `daemon.shutdown`, exit on stdin close.
  - extension: `DaemonClient` spawns the daemon ([daemon-packaging.md](daemon-packaging.md)) with the
    extension host's environment (PATH included), the helper path, a data folder under the extension's global
    storage and the logs folder; stderr goes to the "Dockside" output channel; on an unexpected exit it
    restarts up to three times with a growing delay, then shows an error with "Restart" and "Show Log".
    `deactivate` sends `daemon.shutdown` and kills the process after 3 s.
  - test: kill the daemon by PID; it comes back and the device view reconnects.
- [x] **Dockside panel**: the device and the tool groups in one webview view in the Secondary Side Bar, side by
  side when wide and stacked when narrow. The divider, the group and each group's last tab are kept in the
  webview's state (`setState`); a tab is built the first time it is shown and then stays mounted.
  - core: none.
  - protocol: none.
  - extension: `src/views/DocksidePanel.ts` (create, restore, forward requests and events, queue messages until
    the page says `ready`); `webview/main.tsx` (split), `webview/ToolTabs.tsx` (groups and tabs).
  - test: integration check that the panel opens once, beside the editor, as a `dockside.panel` webview tab.
- [x] **Commands, menus and keybindings** listed above (done: every listed command registered, `devMenu` named
  `dockside.openDevMenu`; palette `when` clauses; no `view/title` buttons; integration check "registers every
  contributed command").
  - core: none.
  - protocol: each command calls one daemon method (defined in its feature document).
  - extension: `registerCommand` for each; disabled through context keys when not applicable.
  - test: every contributed command is registered at activation (a test reads `package.json`).
- [x] **Status bar items**: device, flavour, bundler (done: device `status.ts`, flavour `Flavors.ts`, Run and
  Metro in `RunStatusItem.ts` with `metroItem.ts`; `metroItem.test.ts`; checked by hand: "Metro :8082" after Run).
  - core: none.
  - protocol: `device/selected`, `flavor/selected`, `metro/state` events.
  - extension: `StatusBarItem`s updated from those events.
  - test: selecting a device in the QuickPick updates the item; `metroItem.test.ts` for the bundler's text.
- [x] **Notifications and "show tab" requests** from the daemon.
  - core: `Notifier`, `UiRequests` ([core-extraction.md](core-extraction.md)).
  - protocol: `editor.notify`, `editor.showTab`.
  - extension: `showInformationMessage` / `showWarningMessage` / `showErrorMessage` with the action labels;
    `editor.showTab` reveals the view and selects the tab.
  - test: a crash notification's "Show" action opens the Crashes tab.
- [x] **Data folder migration**: `.tandem` renamed to `.dockside` when the daemon starts (done: `Daemon.hello`
  calls `DataFolderMigration.migrate(root)`; `DataFolderMigrationTest` in `core`; `DaemonTest` checks the rename).
  - core: `DataFolderMigration.migrate(root)` called by the daemon at `daemon.hello`.
  - protocol: none.
  - extension: none.
  - test: `DataFolderMigrationTest` moves to `core`.
- [x] **Workspace trust**: Run and every build command execute the project's code; nothing runs before the
  workspace is trusted.
  - core: none.
  - protocol: none.
  - extension: `capabilities.untrustedWorkspaces` declared; the daemon starts only in a trusted workspace.
  - test: an untrusted window shows Dockside's views with a "Trust this folder" message.

## Depends on

- [architecture.md](architecture.md), [daemon-protocol.md](daemon-protocol.md),
  [daemon-packaging.md](daemon-packaging.md), [webview-ui.md](webview-ui.md), [settings.md](settings.md).

## Acceptance

- Open `examples/expo-app` in VS Code with the extension installed: the Dockside view appears in the Secondary
  Side Bar, the daemon starts (visible in "Dockside" output), the status bar shows the last device.
- Open a folder without a React Native app: no daemon starts and Dockside's commands are hidden.
- `kill` the daemon: it restarts and the device view comes back.

## Gaps, risks, open questions

- Implicit activation by contributed views and commands (no explicit `onView:` / `onCommand:` events needed in
  recent VS Code) is assumed, not checked with Context7.
- `capabilities.untrustedWorkspaces`, `extensionKind: ["ui"]` and `WebviewViewProvider` options
  (`retainContextWhenHidden`) are not checked with Context7 yet.
- Whether the extension host's `process.env` on macOS always holds the login shell's PATH (needed to find
  `node`, `npx`, `pod`, `adb`) when VS Code starts from the Dock is not verified. If not, the daemon keeps
  `ShellEnvironment`'s own login-shell lookup ([core-extraction.md](core-extraction.md)).
- Settled: the panel lives in the Secondary Side Bar (see "VS Code surface"), not in the editor area. As an editor
  tab it took a column, could be dragged into any group and closed like a file; in the side bar it stays on the
  right as in WebStorm, and the developer can still move it (VS Code lets any view be dragged to another
  container). The cost: VS Code 1.106 or later.
