# Run

**Phase:** P1 · **Status:** done (the acceptance passes on an iOS simulator and an Android emulator, see
"Progress notes"; an iOS double run seen once is still open)

## Goal

From VS Code the developer runs the app on the selected device with one command: Dockside finds the app, starts
the device, starts (or reuses) Metro on a free port, skips the native build when the native fingerprint has not
changed, builds and installs otherwise, and launches the app pointed at that Metro. Rebuild and Run forces the
build, Stop cancels it, Reload JS and Open Dev Menu talk to the running app, Back to App closes a component
preview. Metro, Build and Native Logs output appear in the Output group of the Dockside panel, as in WebStorm,
and can also be opened in a VS Code terminal. The run pipeline itself (`AppRunner`, `MetroService`, `BuildCache`) is reused from `core`.

A bundler with `server.tls` in its Metro configuration (Metro 0.83+, Expo CLI 58+) answers only HTTPS and WSS.
`MetroService.probe` asks in plain HTTP first and again over HTTPS when a server took the connection, and
`project/MetroHttp.kt` remembers the scheme per port for the status check, `/message`, `/json/list`, the inspector
socket and `/symbolicate`. Its certificate is trusted without checks only at `localhost` or a literal loopback or
local-interface IP address. Any other host name gets the JDK's normal checks, even one that points at this Mac: names
are not looked up. The app is pointed at it with `RCT_packager_scheme` on iOS and an `https` link for a development
build. The device must trust the certificate (for a simulator,
`xcrun simctl keychain <udid> add-root-cert <certificate-path>`). Android has no scheme setting in React Native, and
Expo CLI 58's manifest still names an `http` bundle URL.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/project/AppRunner.kt` (`RunState` Idle / Working / Launched / Failed,
  `run(forceRebuild)`, `cancel`, `relaunch`, `reload`, `openDevMenu`, `keepReverseTunnel`, `devClientUrl`),
  `project/Metro.kt` (`MetroService.ensureRunning`, port choice and discovery of a bundler already serving the app on
  8081–8181, `restartAfterExit`, `watchExternal`, `broadcast("reload" | "devMenu")`, flavour restart),
  `project/BuildCache.kt` (fingerprint per platform and device, prebuilt flavour), `project/RnProject.kt` (app
  detection), `project/AppIdentity.kt` (bundle id, package, slug, scheme from `expo config --json` or native files),
  `project/NodeCommands.kt` (node, `expo` and `react-native` CLIs, PATH), `project/RunLog.kt` (log files of each
  Metro and build run), `project/DocksideSettings.kt` (`appRoot`, `buildMode`, `metroPort`, `autoMetroPort`,
  `useFingerprintCache`, `customIosBuild`, `customAndroidBuild`, `customFingerprint`, `metroEnv`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (actions *Run App*, *Rebuild and Run App*, *Stop*,
  *Reload JavaScript*, *Open Dev Menu*, *Back to App*), `ui/ProcessConsoleTab.kt` (console following the current
  process, placeholder and note), `ui/DocksideToolWindowFactory.kt` (tabs *Metro*, *Build*, *Native Logs*).
- Tests today: `plugin/src/test/kotlin/dev/dockside/project/AppRunnerIntegrationTest.kt`, `MetroDiscoveryTest.kt`,
  `RecoveryIntegrationTest.kt`, `RunLogTest.kt`.

## Core work

- `AppRunner` and `MetroService` lose `@Service` and `Project`; they take the `DocksideContext` (app root, data dir,
  logger, scheduler).
- `KillableColoredProcessHandler` / `GeneralCommandLine` / `ProcessListener` become the core `ManagedProcess`
  (see [core-extraction](../foundations/core-extraction.md)): start with env and cwd, stream stdout/stderr lines,
  exit code, kill the process tree. `AppRunner.buildProcess` and `MetroService.process` become
  `StateFlow<ManagedProcess?>`.
- `configuredInterpreter()` (IDE Node interpreter) becomes the `dockside.node.path` setting (`NodeLocator`). No
  login-shell PATH probe was added (see Decisions).
- `RunLog.folder()` uses `PathManager.getLogPath()` today; it moves under the daemon's log folder.
- Notifications raised from core go out as the `editor.notify` request (`EditorProtocol.kt`).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `run.start` | request | `{ forceRebuild?: boolean }` → `{}` (returns once started; progress through `run/state`) |
| `run.stop` | request | `{}` → `{}` (cancels the build, stops Metro started by Dockside) |
| `run.reload` | request | `{}` → `{ delivered: boolean }` |
| `run.openDevMenu` | request | `{}` → `{ delivered: boolean }` |
| `run.relaunch` | request | `{}` → `{ relaunched: boolean }` |
| `run.closePreview` | request | `{}` → `{}` (Back to App) |
| `run.getState` | request | `{}` → `{ run, metro, buildNote, processes }` (for a client that connects while a run is going on) |
| `run/state` | event | `{ state: "idle"\|"working"\|"launched"\|"failed", step?: string, device?: Device, appId?: string, message?: string }` |
| `run/buildNote` | event | `{ text: string \| null }` ("No native build needed … fingerprint …") |
| `metro/state` | event | `{ state: "stopped"\|"starting"\|"running"\|"failed", port?: number, external?: boolean, note?: string, message?: string }` |
| `process/started` | event | `{ kind: "metro"\|"build"\|"nativeLog", id: string, commandLine: string, logFile: string \| null }` (no log file for `nativeLog`) |
| `process/output` | event | `{ id: string, stream: "stdout"\|"stderr"\|"system", text: string }` (always sent) |
| `process/exited` | event | `{ id: string, exitCode: number \| null }` |

## VS Code surface

- Commands: `dockside.run` (*Run App*), `dockside.rebuildAndRun`, `dockside.stop`, `dockside.reload`,
  `dockside.openDevMenu`, `dockside.relaunch`, `dockside.backToApp`, `dockside.showMetroOutput`,
  `dockside.showBuildOutput`, `dockside.openRunLog`, `dockside.openOutputInTerminal`.
- Default keybinding for `dockside.reload` when the device view has focus (`r`, as in Metro's own terminal) is an open
  question; a global one is not added.
- Status bar: a run item showing `RunState` (spinner + step while working, the device when launched, an error icon
  when failed). A click shows the Build output while working or failed, reloads when launched, and runs when idle;
  the tooltip carries Metro's port and state.
- Output: the Metro and Build tabs of the panel's Output group render the output with its ANSI colours (a plain
  `OutputChannel` would show escape codes). Each new process clears its tab, as `ProcessConsoleTab` does. A
  bundler reused from outside shows the note in place of output. *Show Run Output in a Terminal* opens the same
  output in a pseudoterminal (*Dockside: Metro*, *Dockside: Build*, *Dockside: Native Logs*).
- The panel's app toolbar has the same buttons (Run, Rebuild and Run, Stop, Reload, Dev Menu).

## Sub-features

- [x] **Run App** (done: core `AppRunner.run`/`runPipeline` on `ManagedProcess`; `run.start`, `run/state`, `run/buildNote`; `RunStatusItem`; e2e "runs the app"): find the app, start the device, start Metro, read the app's identity, check the fingerprint,
  build when needed, install, launch.
  - core: `AppRunner.runPipeline` unchanged on `ManagedProcess`.
  - protocol: `run.start`, `run/state`, `run/buildNote`.
  - extension: `dockside.run`, status bar progress, a "No React Native app found" error offering *Open Settings*
    on `dockside.app.root`.
  - test: `AppRunnerIntegrationTest` (still in `plugin/src/test`); e2e: `dockside.run` on `examples/expo-app` reaches `launched`.
- [x] **Rebuild and Run** (done: `forceRebuild`; e2e "Rebuild and Run starts a build, and Stop ends it"): the same with the fingerprint check skipped.
  - core: `run(forceRebuild = true)`.
  - protocol: `run.start { forceRebuild: true }`.
  - extension: `dockside.rebuildAndRun`.
  - test: e2e checks a `process/started` with `kind: "build"` arrives even when the fingerprint matches.
- [x] **Stop** (done: `run.stop` → `AppRunner.cancel` + `MetroService.stop`; `ManagedProcessTest` kills a child tree): cancel the pipeline and the build process; Metro started by Dockside stops too.
  - core: `AppRunner.cancel`, `MetroService.stop`; `ManagedProcess.kill` takes the process tree (Gradle daemons
    stay, as today).
  - protocol: `run.stop`.
  - extension: `dockside.stop`, enabled while running or Metro is ours (`dockside.isRunning` context key).
  - test: unit test of `ManagedProcess` killing a child tree; manual: Stop during a Gradle build.
- [x] **Metro start with port selection** (done: `MetroService.ensureRunning`; `metro/state` with `external` and note; `MetroDiscoveryTest`; e2e on the configured port): reuse a bundler already serving this app (8081–8181, by
  `X-React-Native-Project-Root`), else the port set by the developer, else the last automatic port when free, else
  the first free one from 8081; `--localhost`, or `--lan` for a physical iPhone or iPad; flavour change restarts it; restarts
  after an unexpected exit (3 times a minute at most); a reused external bundler is watched and replaced if it goes.
  For a physical device a bundler is used only if it serves the app at this Mac's network address (`deviceHost`, which
  the launch uses too): one of ours on localhost only is restarted with `--lan` on the same port, an external one is refused.
  - core: `MetroService` unchanged on `ManagedProcess`.
  - protocol: `metro/state` (with `external` and the note).
  - extension: the panel's Metro tab; status bar tooltip shows the port.
  - test: `MetroDiscoveryTest`; `RecoveryIntegrationTest` still in `plugin/src/test`.
- [x] **Fingerprint skip (`BuildCache`)** (done: store in the daemon's data folder; e2e "runs again without a native build"): no native build when the installed app was built from the same
  fingerprint (Expo fingerprint or the custom command) for this device and flavour.
  - core: `BuildCache` unchanged; its store moves to the daemon's data folder (keyed by app root hash as today).
  - protocol: `run/buildNote`.
  - extension: the note shows in the panel's Build tab.
  - test: e2e: Run twice; the second run has a build note and no build process.
- [x] **Boot device on run** (done: `runPipeline` → `DeviceManager.startSelected`, step "Starting <name>…"): a stopped selected device is booted first.
  - core: `DeviceManager.startSelected`.
  - protocol: `run/state` step "Starting …", `device/activity`.
  - extension: nothing beyond the status bar.
  - test: manual with the simulator shut down.
- [x] **Launch pointed at our Metro** (done: unchanged core; `Simctl.writeAppDefault`, `adb reverse`, `Devicectl.launch`): iOS `RCT_jsLocation` launch argument and app default; dev-client
  `exp+<slug>://expo-development-client/?url=` link; Android `adb reverse` (and 8081 → port), `ACCESS_LOCAL_NETWORK`
  grant, `debug_http_host`, reverse tunnel kept while running; cabled iPhone through `devicectl` with the Mac's
  address.
  - core: unchanged.
  - protocol: none new.
  - extension: none.
  - test: covered by `AppRunnerIntegrationTest`; manual on a port other than 8081 (set `dockside.metro.port`).
- [x] **Reload JS, Dev Menu, relaunch** (done: `MetroService.broadcast`, `AppRunner.relaunch`; commands and panel toolbar; e2e "reloads and opens the dev menu through the bundler"): Metro's `/message` socket broadcast of `reload` and `devMenu`; relaunch
  for settings read at start.
  - core: `AppRunner.reload/openDevMenu/relaunch`.
  - protocol: `run.reload`, `run.openDevMenu`, `run.relaunch`.
  - extension: commands and toolbar buttons; a warning when `delivered` is false.
  - test: manual: Reload changes the app after an edit; Dev Menu opens on both platforms.
- [x] **Back to App** (done: `run.closePreview` → `PreviewService.close`, `dockside.backToApp` in the palette while launched; no toolbar button): closes a component preview and shows the app again.
  - core: the preview service's close (see [component-previews](../inspect/component-previews.md)).
  - protocol: `run.closePreview`.
  - extension: `dockside.backToApp`, shown while the app is launched (`dockside.isLaunched`); there is no
    `dockside.previewShown` key.
  - test: covered by the previews document.
- [x] **Build and Metro output**: one Output tab per kind, cleared per process, log files kept (`RunLog`).
  - core: `RunLog` under the daemon's log folder.
  - protocol: `process/started`, `process/output`, `process/exited`.
  - extension: the extension keeps each kind's output (`ProcessTerminal`) and forwards it to the panel
    (`view.output` for the text so far, `view/output` events after). Each tab has *Open Log File*
    (`dockside.openRunLog`) and *Show in a Terminal* (`dockside.openOutputInTerminal`: a `Pseudoterminal` that
    writes the text with `\n` → `\r\n`).
  - test: `RunLogTest`; e2e: Metro output contains "Waiting on" (Expo) after Run.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md): `ManagedProcess`, `DocksideContext`.
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [foundations/extension-shell.md](../foundations/extension-shell.md),
  [foundations/settings.md](../foundations/settings.md) (`dockside.app.root`, `dockside.build.mode`,
  `dockside.build.iosCommand`, `dockside.build.androidCommand`, `dockside.build.fingerprintCache`,
  `dockside.build.fingerprintCommand`, `dockside.metro.port`, `dockside.metro.env`, `dockside.node.path`), [foundations/testing.md](../foundations/testing.md).
- [device.md](device.md) (selection and boot), [flavours.md](flavours.md) (env passed to every step).

## Acceptance

On `examples/expo-app`:

1. iOS simulator selected, no Metro running: `Dockside: Run App`. The status bar walks through "Starting the
   bundler…", "Checking native fingerprint…", a build when the app is not installed, "Launching
   dev.dockside.examples.expoapp…"; the app opens on the home screen. The Metro tab shows Expo's output.
2. Run again: the Build tab shows "No native build needed", the app relaunches in a few seconds.
3. Edit a text in `examples/expo-app/src/app/index.tsx`: Fast Refresh shows it. `Dockside: Reload JS` reloads,
   `Dockside: Open Dev Menu` opens the menu.
4. Start `npx expo start --port 8082` in a terminal first, then Run: Dockside reuses 8082 and the Metro tab
   shows the note about the external bundler.
5. Android emulator selected: Run, then `adb kill-server` in a terminal; within seconds the app still reloads (the
   reverse tunnel is re-applied).
6. Rebuild and Run, then Stop during the build: the build ends, the state goes back to idle.

## Gaps, risks, open questions

- VS Code started from the Dock or Finder does not get the shell PATH. There is no PATH probe; `NodeLocator`
  finds Node and `dockside.node.path` overrides it (see Decisions).
- `AppRunnerIntegrationTest` and `RecoveryIntegrationTest` are still in `plugin/src/test`, not ported to `core`.
- `AppRunner`'s "no React Native app" error still says "Settings | Tools | Dockside" (JetBrains wording).
- Should Run also be a `launch.json` configuration (`"type": "dockside"`) so F5 works? It would need a debug adapter
  or a `DebugConfigurationProvider` that runs `run.start` then attaches js-debug; see [debugger.md](debugger.md).
- Several VS Code windows on one repository share one daemon or start one each; Metro ports must not clash (the
  automatic port logic already handles several IDE windows).

## Progress notes

Done on `feature/vscode-run`:

- core: `ManagedProcess.follow(listener)` adds a listener and returns the output it missed, as one step. The
  daemon needs it because `AppRunner` and `MetroService` publish a process after starting it.
- daemon: `RunDomain` (`run.getState`, `run.start`, `run.stop`, `run.reload`, `run.openDevMenu`, `run.relaunch`,
  `run.closePreview`; events `run/state`, `run/buildNote`, `metro/state`, `process/started|output|exited`).
  A process's output goes out from its first line, bursts of one stream merged into one message.
  `RunDomainTest` covers this, a process that ended before it was followed, and the external-bundler status.
- extension: `src/run/`. Commands `dockside.run`, `rebuildAndRun`, `stop`, `reload`, `openDevMenu`, `relaunch`
  (new), `backToApp`, `showMetroOutput`, `showBuildOutput`, `openRunLog`. The run status item: *Run*, the step
  with a spinner, *Reload* once launched, or an error. Context keys `dockside.isRunning` and
  `dockside.isLaunched` (new). Files are saved before a run.
- Output: the extension keeps each process's output since it started (1 MB at most). The panel's Metro and Build
  tabs show it, and *Show Run Output in a Terminal* writes it into a pseudoterminal, so nothing is lost when a tab
  or terminal is closed.
- Tests: unit tests for the output buffer (CRLF, a progress line, the limit) and the ANSI renderer. Integration
  checks: `run.getState`, Reload without a bundler, the panel, and a terminal opening. With
  `DOCKSIDE_E2E_DEVICE=<simulator UDID or AVD name>` they also run the app, run it again without a build, reload,
  restart the adb server and reload again (Android), and stop during a rebuild. They rebuild and relaunch the app,
  so they need a device nobody else is using.
- Acceptance, 2026-12-09, VS Code 1.149, with `npx expo start --port 8082` already running (steps 4 and 5):
  - iPhone 17 simulator: build and launch in 146–178 s, run again without a build in 2.8 s, Reload delivered.
    Metro was reused on 8082 and reported as external; Stop left it running.
  - Android emulator (API 37): build and launch in 58 s, run again in 3.5 s. After `adb kill-server` the reverse
    rule for 8082 was back and Reload delivered within 1 s. The daemon log did not survive the test run, so it is
    not shown whether Dockside re-applied the rule or it outlived the restart.

Still to do:

- Once, the first iOS run went from *Building* to idle and started over: two runs and four build processes for one
  `dockside.run`. Traced again with a log of every `AppRunner.run` call, it did not happen: one `run.start` from
  the extension, one build. Not reproduced; watch for it.
- An Android build right after a build stopped with Stop failed once (exit code 1) and passed on the next try;
  probably a Gradle lock left by the stopped build.

Decisions:

- The settings keep the names from [settings](../foundations/settings.md) as they are today: `dockside.app.root`,
  `dockside.build.*` and `dockside.metro.*`, not `dockside.run.*`. The Node interpreter is `dockside.node.path`
  (machine-overridable), which the daemon gets in hello and core reads through `NodeLocator`. No login-shell PATH
  probe: on macOS, VS Code resolves the login shell's environment itself when started from the Dock, and the
  daemon inherits it from the extension host.
- *Back to App* shows while the app is launched; `dockside.previewShown` comes with
  [component previews](../inspect/component-previews.md).
- The run buttons are in the panel's app toolbar, as in WebStorm (the views and their title bars are gone).
- Checked on the iPhone 17 simulator in VS Code 1.149: the panel opens beside the code; picking the device starts
  the stream and enables the toolbar; Run shows the step in the status line and the status bar; the Metro tab
  shows Expo's output and the Build tab xcodebuild's, live; Stop ends the build and our Metro.
- No keybinding for Reload.
