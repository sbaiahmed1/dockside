# Flavours

**Phase:** P1 · **Status:** not started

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
- `FlavorService` loses `@Service`; the saved choice moves from `DocksideSettings.state.flavor` (workspace file) to
  the daemon's per-workspace state, mirrored by the `dockside.run.flavor` setting (workspace scope) so it can be set
  in `.vscode/settings.json`.
- The daemon watches `package.json`, `app.config.*`, `.env.*`, `fastlane/.env.*` and `eas.json` for changes and calls
  `refresh()` (today it is refreshed on every Run and when the panel opens).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `flavor.list` | request | `{ refresh?: boolean }` → `{ variable: string \| null, flavors: { name, env }[], default: string \| null, sources: string[], selected: string \| null }` or `null` |
| `flavor.select` | request | `{ name: string }` → `{ selected: string }` |
| `flavor/changed` | event | same shape as `flavor.list`'s result |

## VS Code surface

- Status bar item `$(layers) int` next to the device item, shown only when `flavor.list` is not null; click runs
  `dockside.selectFlavor`.
- Command `dockside.selectFlavor`: QuickPick of the flavours, with `description` = the variables
  (`APP_ENV=int`), the default marked, `detail` = where they were found (`app.config.ts, package.json`).
- The device view toolbar shows the same picker.
- Setting `dockside.run.flavor` (string, workspace).

## Sub-features

- [ ] **Discovery**: package.json scripts, app config, `.env.<name>`, eas.json; the variable with the most
  evidence wins; eas.json profiles with their own env when no variable is found.
  - core: `FlavorDetector` unchanged; file watching in the daemon.
  - protocol: `flavor.list`, `flavor/changed`.
  - extension: status bar item visibility follows the event.
  - test: `FlavorsTest` stays in Kotlin; a contract test returns its fixture through `flavor.list`.
- [ ] **Picker**: status bar and device view; the saved choice is kept if the app still has it, else the config's
  default, else the first.
  - core: `FlavorService.current/select`.
  - protocol: `flavor.select`.
  - extension: `dockside.selectFlavor` QuickPick; after a change, an information message "Flavour qua: Run App
    builds and starts it (the bundler restarts with it)" with a *Run App* button.
  - test: e2e: select a flavour, reload the window, the status bar still shows it.
- [ ] **Env passed through**: the flavour's variables go to `expo config`, prebuild, the build, the fingerprint and
  Metro.
  - core: `FlavorService.env()` used by `AppIdentityResolver`, `AppRunner.build`, `BuildCache.fingerprint`,
    `MetroService.ensureRunning`, unchanged.
  - protocol: none.
  - extension: none.
  - test: `FlavorRunIntegrationTest` on `core`.
- [ ] **Per-flavour build cache**: the native folder generated for another flavour forces a rebuild; the fingerprint
  includes the flavour env.
  - core: `BuildCache.prebuiltFlavor/recordPrebuild` unchanged.
  - protocol: `run/buildNote` (see [run.md](run.md)).
  - extension: none.
  - test: e2e: Run with `int`, switch to `prd`, Run: a build happens; switch back: a build happens again.
- [ ] **Metro restart on change**: a bundler Dockside started for another flavour is restarted on the same port; an
  external one is reused as it is.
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

- File watching: `vscode.workspace.createFileSystemWatcher` in the extension or a JVM watcher in the daemon? The
  daemon watcher keeps the logic in core but costs a watcher per workspace; the extension watcher can call
  `flavor.list { refresh: true }`. Leaning to the extension watcher.
- Should the chosen flavour be a setting (shared through `.vscode/settings.json` in git) or per-machine state only,
  as in JetBrains (workspace file)? A team sharing the setting could surprise each other. Open.
