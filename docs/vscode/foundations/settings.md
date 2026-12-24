# Settings

**Phase:** P1 · **Status:** done

## Goal

Give VS Code users the same choices as Settings | Tools | Dockside in the JetBrains IDE, as ordinary VS Code
settings (`contributes.configuration`), and keep the remembered values that are not choices (last device,
automatic Metro port, chosen flavour, history) out of `settings.json`.

## JetBrains reference

- `plugin/src/main/kotlin/dev/dockside/project/DocksideSettings.kt`: `DocksideSettings.State`, stored in the
  workspace file (machine-specific, not shared through the repository). Fields: `appRoot`, `buildMode`
  (`AUTO`, `EXPO`, `REACT_NATIVE_CLI`, `CUSTOM`), `metroPort` (0 = automatic), `autoMetroPort`,
  `settingsVersion`, `useFingerprintCache`, `customIosBuild`, `customAndroidBuild`, `customFingerprint`,
  `metroEnv`, `flavor`, `autoAttachDebugger`. `loadState` migrates version 1 (the automatic port saved as
  `metroPort`).
- `plugin/src/main/kotlin/dev/dockside/settings/DocksideConfigurable.kt`: the settings page, groups App (app
  folder with the detected one as a hint, build mode, the two custom build commands shown only for Custom),
  Bundler (Metro port), Builds (fingerprint cache, fingerprint command), Debugging (auto-attach), AI Agents
  (add to Claude Code, add to Claude Desktop, the command to copy).
- Values remembered outside the settings page (`PropertiesComponent`): `dockside.lastDevice`
  (`device/DeviceManager.kt`), `dockside.followEditorCursor` (`inspector/ElementLocator.kt`),
  `dockside.push.presets` (`settings/PushService.kt`), `dockside.startup.history` (`perf/StartupService.kt`),
  tab memory (`ui/ToolTabs.kt`), `dockside.sideBySideDocked` (`ui/DocksideToolWindowFactory.kt`).
- Secret: the Figma token in `PasswordSafe` (`overlay/DesignOverlayService.kt`).
- Inspections can be switched off or changed in level in the IDE's inspection profile
  (`plugin/src/main/resources/META-INF/plugin.xml`: `DocksideAccessibility`, `DocksideProjectHealth`,
  `DocksideHardcodedText`, `DocksideLegacyArchitecture`).

## Core work

- `SettingsStore` in `core` holds the settings as one data class ([core-extraction.md](core-extraction.md)).
  `DebugService.autoAttach`, `MetroService`, `AppRunner` and `RnProjectDetector` read it instead of
  `DocksideSettings.getInstance(project).state`.
- `autoMetroPort` and `flavor` move from the settings to `KeyValueStore` (core's `Remembered`, keys
  `dockside.flavor` and `dockside.metro.autoPort`): they are state, not choices. A value an older version saved in
  the settings is moved to the store the first time it is read, in both IDEs. `settingsVersion` stays: it is the
  format of the JetBrains workspace file, and the daemon does not migrate VS Code's settings.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `daemon.hello` | request | carries `settings: SettingsParams` (every setting, plus `flavor` from an older extension's `workspaceState`, used while the daemon remembers none) |
| `settings.update` | request | `{ settings: SettingsParams }` → `{}` (every setting on each change; a field left out keeps its value) |
| `settings.get` | request | `{}` → `SettingsParams` (what the daemon uses now; no `flavor`) |

## VS Code surface

### `contributes.configuration`

Title "Dockside". Scopes as defined by VS Code (verified with Context7: `application`, `machine`,
`machine-overridable`, `window`, `resource`, `language-overridable`; the default is `window`).

| Setting | Type, default | Scope | From |
|---|---|---|---|
| `dockside.app.root` | string, `""` (detect) | `resource` | `appRoot` |
| `dockside.build.mode` | enum `auto`, `expo`, `reactNativeCli`, `custom`; `auto` | `resource` | `buildMode` |
| `dockside.build.iosCommand` | string, `""`; "Must print the path of the built .app as its last line. DOCKSIDE_DEVICE_ID is set." | `resource` | `customIosBuild` |
| `dockside.build.androidCommand` | string, `""`; "Must print the path of the built .apk as its last line." | `resource` | `customAndroidBuild` |
| `dockside.build.fingerprintCache` | boolean, `true`; "Skip native builds when nothing native changed (uses @expo/fingerprint)." | `resource` | `useFingerprintCache` |
| `dockside.build.fingerprintCommand` | string, `""`; "Its last output line is the fingerprint. DOCKSIDE_PLATFORM is ios or android." | `resource` | `customFingerprint` |
| `dockside.metro.port` | integer 0 to 65535, `0` (automatic: reuse this project's bundler on 8081 to 8181, else a free port) | `resource` | `metroPort` |
| `dockside.metro.env` | object of strings, `{}` | `resource` | `metroEnv` |
| `dockside.debugger.autoAttach` | boolean, `true` | `resource` | `autoAttachDebugger` |
| `dockside.recording.showTouches` | boolean, `true` | `resource` | `showTouchesInRecordings` |
| `dockside.recording.shortenStillParts` | boolean, `false` | `resource` | `shortenStillParts` |
| `dockside.inspector.followEditorCursor` | boolean, `true` | `window` | `dockside.followEditorCursor` |
| `dockside.diagnostics.accessibility` | boolean, `true` | `resource` | `DocksideAccessibility` inspection |
| `dockside.diagnostics.hardcodedText` | boolean, `true` | `resource` | `DocksideHardcodedText` inspection |
| `dockside.diagnostics.projectHealth` | boolean, `true` | `resource` | `DocksideProjectHealth` inspection |
| `dockside.diagnostics.legacyArchitecture` | boolean, `true` | `resource` | `DocksideLegacyArchitecture` inspection |
| `dockside.node.path` | string, `""` (PATH) | `machine-overridable` | IDE's Node interpreter |
| `dockside.daemon.path` | string, `""` (bundled) | `machine` | new, for development |
| `dockside.daemon.jvmArgs` | array of strings, `[]` | `machine` | new |

The custom build commands are only shown as relevant when `dockside.build.mode` is `custom` (in the
description; VS Code settings cannot hide each other).

### Not settings

| Value | Where it goes |
|---|---|
| last device, automatic Metro port, chosen flavour, push presets, startup history | `KeyValueStore` in the daemon |
| last tab per group, side-by-side layout | the extension's `workspaceState` |
| Figma token | `SecretStorage`, set with the command `dockside.design.setFigmaToken`, read through `editor.secret` |
| AI Agents group | the command `dockside.connectClaude` (see `agents/mcp.md`) |

### Commands

- `dockside.openSettings`: `workbench.action.openSettings` filtered on `@ext:<publisher>.dockside`.

## Sub-features

- [x] **Configuration schema**: every row of the table above in `package.json`, with descriptions taken from
  the plugin's comments.
  - core: none.
  - protocol: none.
  - extension: `contributes.configuration`.
  - test: a test checks every `DocksideSettings.State` field is either a setting or listed under "Not
    settings".
  - done: `vscode/test/unit/settings.test.ts` reads core's `ProjectSettings.kt` and `package.json`. The rows
    `dockside.inspector.followEditorCursor` and `dockside.diagnostics.*` are left for the features that use them
    (element inspector, accessibility, translations, health, new architecture): a setting that does nothing yet
    would mislead.
- [x] **Sync to the daemon**: the whole object at start and on change.
  - core: `SettingsStore` with a change flow; Metro, the runner and the debugger react as when the settings
    page is saved.
  - protocol: `settings.update`, `settings/problem`.
  - extension: `workspace.getConfiguration("dockside", folderUri)` per app folder;
    `onDidChangeConfiguration` with `affectsConfiguration("dockside", folderUri)`.
  - test: changing `dockside.metro.port` while Metro runs takes effect at the next Run, as in the plugin.
  - done: no change flow was needed: Metro, the runner and the debugger read `SettingsStore` at each use. The
    extension sends `settings.update` for every `dockside.*` change except `dockside.daemon.*` (asks to restart the
    daemon) and `dockside.app.root` (asks to reload the window: the extension finds the app at activation). The Node
    path is read at each use too.
- [x] **Remembered values** moved to `KeyValueStore`.
  - core: `autoMetroPort`, `flavor` read and written there.
  - protocol: none.
  - extension: none.
  - test: the flavour chosen in the status bar survives a window reload without touching `settings.json`.
  - done: the extension no longer writes the flavour to `workspaceState`; the flavour check survives a daemon
    restart through the daemon's store.
- [x] **App folder hint**: the detected folder shown when `dockside.app.root` is empty.
  - core: `project.detect`.
  - protocol: as above.
  - extension: a `settings/problem` warning, and the detected folder shown in the device view when nothing is
    configured.
  - test: a wrong folder gives a warning with "Open Settings".
  - done differently: with a wrong `dockside.app.root` the extension finds no app and starts no daemon, so the
    warning comes from the extension (`appRootProblem`), with "Open Settings" on that setting, and the panel says
    the same. No `settings/problem` event. The detected folder is printed in the Dockside output.
- [x] **Figma token** in `SecretStorage`.
  - core: `SecretStore`.
  - protocol: `editor.secret`.
  - extension: `dockside.design.setFigmaToken` (password input box).
  - test: the token is never written to `settings.json` or logs.
  - done: `dockside.design.setFigmaToken` stores it under the name core's design overlay reads through
    `editor.secret`; an empty answer removes it. Checked by hand only: the design overlay is a P3 feature.

## Depends on

- [core-extraction.md](core-extraction.md), [daemon-protocol.md](daemon-protocol.md),
  [extension-shell.md](extension-shell.md).

## Acceptance

On `examples/expo-app`:

- [x] Set `dockside.metro.port` to 8090: Run starts Metro on 8090 and the app connects.
- [x] Set `dockside.build.mode` to `custom` with an iOS command that prints an `.app` path: Run installs that app.
- [x] Turn `dockside.debugger.autoAttach` off: the next app start does not open a debug session.
- [ ] Turn `dockside.diagnostics.accessibility` off: the accessibility warnings leave the Problems view. Waits for
  the accessibility diagnostics (P3).

Results (`vscode/test/integration/suite/index.cjs`):

- "applies settings without restarting the daemon, and keeps the flavour out of them": port, auto-attach and
  bundler variables reach the daemon (`settings.get`) and go back to their defaults, with the same daemon process.
- "starts Metro on the port set in the settings": Metro on 8090, app launched.
- "runs a custom build command and installs the app it prints": the command prints the path of a copy of the app
  (`.app` on the simulator, `.apk` pulled from the emulator); Rebuild and Run builds, installs and launches it.
  It found a bug shared with the JetBrains plugin: in custom mode the bundler was started with the React Native
  CLI's `start`, which an Expo app does not have. The bundler now follows the project (`MetroService.bundlerMode`).
- Auto-attach off is covered by the debugger check (docs/vscode/run-debug/debugger.md).

## Gaps, risks, open questions

- `contributes.configuration` scopes are verified with Context7; `affectsConfiguration` with a resource and
  `SecretStorage` are not checked yet.
- Workspace settings usually live in `.vscode/settings.json`, which teams commit. The plugin keeps these values
  machine-specific. Custom build commands committed by a team are useful, but a team member's local port is
  not; the descriptions should say so.
- Importing a user's JetBrains settings (from `.idea/workspace.xml`, component `DocksideSettings`) is possible
  but not planned.
- Multi-root workspaces: settings are read per app folder; one daemon per folder ([architecture.md](architecture.md)).

## Progress notes

- Started with the Debugger feature (`feature/vscode-debugger`): `settings.update` exists in the daemon (`{ settings:
  SettingsParams }`, only the fields given change) and the extension sends `dockside.debugger.autoAttach` through it
  when it changes, without a restart. The other `dockside.*` settings still ask to restart the daemon.

- Done on `feature/vscode-settings`:
  - Fixed: the daemon ran the JetBrains format migration on VS Code's settings, which took `dockside.metro.port`
    for the automatic port, so a port set in VS Code was ignored. It no longer migrates them.
  - `settings.update` carries every setting, so putting one back to its default reaches the daemon; `metroPort` 0
    is sent as 0, not left out.
  - Acceptance results are under "Acceptance".
