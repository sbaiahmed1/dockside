# Extension shell

**Phase:** P0 · **Status:** in progress (`vscode/` on `feature/vscode-extension-shell`: activation, app
detection, the daemon's lifecycle, the four views, the device status bar item, the `editor.*` answers and
workspace trust; the device view streams and takes touches, buttons and keys)

## Goal

The VS Code extension's frame: it activates in a React Native or Expo workspace, finds the app, starts and
watches the daemon, and gives Dockside its place in the window (a views container, status bar items,
commands). Every feature document plugs into this shell. In the JetBrains plugin the same role is played by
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

- `engines.vscode`: at least `^1.57.0` (efficient `ArrayBuffer` transfer to webviews, verified with Context7);
  the exact minimum is set by the newest API the features use.
- `activationEvents`: `workspaceContains:package.json` (verified with Context7: `workspaceContains:<glob>`),
  then the extension checks for `react-native` itself, as `RnProjectDetector` does.
- `viewsContainers.activitybar`: `dockside` (title "Dockside", a single-colour SVG icon). Views in it, all
  webview views:
  - `dockside.device`: the device screen, its toolbar and the device picker;
  - `dockside.inspect`, `dockside.data`, `dockside.ship`: one view per group, with the group's tools as tabs
    (the same order as `DocksideToolWindowFactory`).
  - The Output group becomes output channels or terminals, decided in `run-debug/run.md`.
  Users can move the container to the secondary side bar to get the JetBrains layout (device on the right).
- `commands` (all `dockside.<verb>`), with `"category": "Dockside"`:
  `dockside.run`, `dockside.rebuildAndRun`, `dockside.stop`, `dockside.reload`, `dockside.devMenu`,
  `dockside.selectDevice`, `dockside.selectFlavor`, `dockside.showDevice`, `dockside.showTool` (argument: tab
  name), `dockside.restartDaemon`, `dockside.showDaemonLog`, `dockside.openSettings`, `dockside.connectClaude`,
  `dockside.runExpoDoctor`, `dockside.upgrade`.
- `menus`: `view/title` buttons on `dockside.device` (Run, Stop, Reload, device settings);
  `commandPalette` entries hidden with `when: dockside.hasApp` false.
- `configuration`: see [settings.md](settings.md).

### Status bar

| Item | Text | Click |
|---|---|---|
| Device | `$(device-mobile) iPhone 17 Pro` or "No device" | `dockside.selectDevice` (QuickPick from `device.list`) |
| Flavour | `$(symbol-enum) staging` (hidden when the app has one flavour) | `dockside.selectFlavor` |
| Bundler | `$(server-process) Metro :8081`, spinning while starting, warning when failed | shows the Metro output |

### Context keys

`dockside.hasApp`, `dockside.daemonRunning`, `dockside.appConnected`, `dockside.platform` (`ios` or
`android`), used in `when` clauses of commands and menus.

## Sub-features

- [x] **Scaffold**: `vscode/` package with TypeScript, esbuild, ESLint, the `package.json` above. ESLint is not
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
- [x] **Views container and lazy views**: the four views above, each loading its webview only when shown. The last
  tab of a group is kept in the webview's state (`setState`), which VS Code keeps per view.
  - core: none.
  - protocol: none.
  - extension: one `WebviewViewProvider` per view ([webview-ui.md](webview-ui.md)); the last tab of each
    group remembered in `workspaceState` (as `ToolTabs.kt` remembers it).
  - test: opening the container creates only the visible views.
- [ ] **Commands, menus and keybindings** listed above. Done: `selectDevice`, `shutdownDevice` (new), `showDevice`,
  `showTool`, `restartDaemon`, `showDaemonLog`, `openSettings`; the others come with run, flavours, Claude and
  health.
  - core: none.
  - protocol: each command calls one daemon method (defined in its feature document).
  - extension: `registerCommand` for each; disabled through context keys when not applicable.
  - test: every contributed command is registered at activation (a test reads `package.json`).
- [ ] **Status bar items**: device, flavour, bundler. Done: device (the QuickPick lists iOS and Android apart,
  running devices filled, and refreshes while open).
  - core: none.
  - protocol: `device/selected`, `flavor/selected`, `metro/state` events.
  - extension: three `StatusBarItem`s updated from those events.
  - test: selecting a device in the QuickPick updates the item.
- [x] **Notifications and "show tab" requests** from the daemon.
  - core: `Notifier`, `UiRequests` ([core-extraction.md](core-extraction.md)).
  - protocol: `editor.notify`, `editor.showTab`.
  - extension: `showInformationMessage` / `showWarningMessage` / `showErrorMessage` with the action labels;
    `editor.showTab` reveals the view and selects the tab.
  - test: a crash notification's "Show" action opens the Crashes tab.
- [ ] **Data folder migration**: `.tandem` renamed to `.dockside` when the daemon starts.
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

- Open `examples/expo-app` in VS Code with the extension installed: the Dockside icon appears in the activity
  bar, the daemon starts (visible in "Dockside" output), the status bar shows the last device.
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
- One views container cannot show the device and a tool side by side the way the JetBrains tool window does.
  Options: device in the container and tools in a webview panel in the editor area, or the reverse. Decide with
  the device and styles documents.
