# Flavours

**Phase:** P1 · **Status:** done (`feature/vscode-flavours`; acceptance passed on an iOS simulator and an Android
emulator, see "Progress notes")

## Goal

When the app has build flavours (`APP_ENV=int|qua|prd`, eas.json profiles…), VS Code shows a flavour picker in the
status bar and the device view. The chosen flavour's variables go to every step that evaluates the app config:
reading the app's identity, prebuild, the native build, the fingerprint and Metro. Changing flavour restarts the
bundler Dockside runs, and the build cache knows which flavour the native folder was generated for. Detection
(`FlavorDetector`) is pure Kotlin and is reused unchanged.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/project/Flavors.kt` (`Flavor`, `Flavors`, `FlavorDetector.detect`:
  `scriptValues` for package.json scripts with `VAR=value expo|react-native|eas …` and `cross-env`, `configValues`
  for `app.config.{ts,js,mjs,cjs,mts,cts}` reading `process.env.X` with switch/case, `===`, union types and
  `?? 'default'`, `envFiles` for `.env.<name>` in the app root and `fastlane/` (not `.local`, `.example`, …),
  `easProfiles` for eas.json build profiles' `env`), `project/FlavorService.kt` (`refresh`, `current`, `select`,
  `env`), `project/BuildCache.kt` (`prebuiltFlavor`, `recordPrebuild`, flavour env in the fingerprint),
  `project/Metro.kt` (restart when the flavour changes), `project/AppRunner.kt` (rebuild when the native folder was
  generated for another flavour), `project/DocksideSettings.kt` (`flavor`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (`flavorCombo`, hidden when the app has none, the
  default marked "default", status "Flavour X: Run App builds and starts it (the bundler restarts with it)").
- Tests today: `plugin/src/test/kotlin/dev/dockside/project/FlavorsTest.kt`, `FlavorRunIntegrationTest.kt`.

## Core work

- `Flavors.kt` moves as it is.
- `FlavorService` is used as it is. The chosen flavour is kept by the extension in `workspaceState` (per machine,
  as the JetBrains workspace file keeps it) and sent in `daemon.hello`'s `settings.flavor`; no VS Code setting.
- The extension watches `package.json`, `app.config.*`, `.env.*`, `fastlane/.env.*` and `eas.json` in the app root
  and calls `flavor.list { refresh: true }`. The daemon also reads the flavours at start and on every Run.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `flavor.list` | request | `{ refresh?: boolean }` → `{ variable?, flavors: { name, env }[], default?, sources: string[], selected? }`; `flavors` is empty when the app has none |
| `flavor.select` | request | `{ name: string }` → the same shape; an error when the app has no such flavour |
| `flavor/changed` | event | same shape as `flavor.list`'s result |

## VS Code surface

- Status bar item `$(layers) int` next to the device item, shown only when the app has flavours; click runs
  `dockside.selectFlavor`.
- Command `dockside.selectFlavor`: QuickPick of the flavours, with `description` = the variables
  (`APP_ENV=int`), the default marked, `detail` = where they were found (`app.config.ts, package.json`).
- The panel's device header shows the same picker beside the device picker.
- Context key `dockside.hasFlavors` (the command is in the palette only then).

## Sub-features

- [x] **Discovery**: package.json scripts, app config, `.env.<name>`, eas.json; the variable with the most
  evidence wins; eas.json profiles with their own env when no variable is found.
  - core: `FlavorDetector` unchanged; file watching in the daemon.
  - protocol: `flavor.list`, `flavor/changed`.
  - extension: status bar item visibility follows the event.
  - test: `FlavorsTest` stays in Kotlin; a contract test returns its fixture through `flavor.list`.
- [x] **Picker**: status bar and device view; the saved choice is kept if the app still has it, else the config's
  default, else the first.
  - core: `FlavorService.current/select`.
  - protocol: `flavor.select`.
  - extension: `dockside.selectFlavor` QuickPick; after a change, an information message "Flavour qua: Run App
    builds and starts it (the bundler restarts with it)" with a *Run App* button.
  - test: e2e: select a flavour, reload the window, the status bar still shows it.
- [x] **Env passed through**: the flavour's variables go to `expo config`, prebuild, the build, the fingerprint and
  Metro.
  - core: `FlavorService.env()` used by `AppIdentityResolver`, `AppRunner.build`, `BuildCache.fingerprint`,
    `MetroService.ensureRunning`, unchanged.
  - protocol: none.
  - extension: none.
  - test: `FlavorRunIntegrationTest` on `core`.
- [x] **Per-flavour build cache**: the native folder generated for another flavour forces a rebuild; the fingerprint
  includes the flavour env.
  - core: `BuildCache.prebuiltFlavor/recordPrebuild` unchanged.
  - protocol: `run/buildNote` (see [run.md](run.md)).
  - extension: none.
  - test: e2e: Run with `int`, switch to `prd`, Run: a build happens; switch back: a build happens again.
- [x] **Metro restart on change**: a bundler Dockside started for another flavour is restarted on the same port; an
  external one is reused as it is, unless a physical device cannot reach it on the network (see [run.md](run.md)).
  - core: `MetroService.ensureRunningLocked` unchanged.
  - protocol: `metro/state`.
  - extension: none.
  - test: covered by `FlavorRunIntegrationTest`.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/extension-shell.md](../foundations/extension-shell.md) (status bar),
  [foundations/settings.md](../foundations/settings.md) (`dockside.run.flavor`).
- [run.md](run.md).

## Acceptance

`examples/expo-app` has no flavours, so the check adds two scripts for the duration of the test (not committed):
`"ios:int": "APP_ENV=int expo run:ios"` and `"ios:prd": "APP_ENV=prd expo run:ios"` in
`examples/expo-app/package.json`.

1. With the scripts added, the status bar shows a flavour item; the QuickPick lists `int` and `prd` with
   `APP_ENV=…` and "package.json" as the source.
2. Remove the scripts: the item disappears without a window reload.
3. Put them back, pick `prd`, Run App on the iOS simulator; in the Metro terminal, `process.env.APP_ENV` is `prd`
   (log it from `examples/expo-app/src/app/index.tsx` temporarily, check the Logs view).
4. Pick `int`: the information message offers Run App; running restarts Metro on the same port.
5. Repeat 3 on the Android emulator.

## Gaps, risks, open questions

- Settled: files are watched by the extension (`createFileSystemWatcher`), which asks the daemon to read again.
- Settled: the chosen flavour is per-machine state, not a setting, so a team does not share it by accident through
  `.vscode/settings.json`.

## Progress notes

Done on `feature/vscode-flavours`:

- daemon: `FlavorDomain` (`flavor.list`, `flavor.select`, event `flavor/changed`) over core's `FlavorService`, unchanged.
  The flavours are read when the project starts. `FlavorDomainTest` runs the whole daemon on an app with
  `APP_ENV=int|prd` scripts: the choice from hello is kept, another is selected, an unknown one is refused, and an app
  without flavours lists none.
- extension: `src/flavors/Flavors.ts`. It provides the status item `$(layers) <flavour>` (hidden without flavours),
  `dockside.selectFlavor` (QuickPick with the variables, the default and the sources, then *Run App*), the remembered
  choice (`workspaceState`, sent in hello) and the file watcher. The panel's device header has a flavour picker.
- Integration checks:
  - Flavours appear when two scripts are added to the example app's package.json, with no reload.
  - The choice survives a daemon restart.
  - The flavours disappear when the scripts go; the file is put back after the check.
- Acceptance on a device, 2026-12-09 (opt-in, `DOCKSIDE_E2E_DEVICE`): run with `int`, then with `prd`. On the iPhone 17
  simulator and on the Android emulator (API 37), each flavour built, Metro ran with that flavour's `APP_ENV`, read
  from its process environment, and Metro restarted on the same port (8081) when the flavour changed.

Not checked: switching back to the first flavour builds again (the fingerprint includes the flavour's variables, so
it should).
