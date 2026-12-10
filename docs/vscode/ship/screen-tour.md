# Screen tour

**Phase:** P4 · **Status:** done

## Goal

In VS Code, the Previews view's **Screen Tour** menu visits every Expo Router route of the running app, in light
and dark mode, with animations off (Reduce Motion; Android animation scales 0; the app reloaded so screens mount
without them), and captures each screen. **Save Baseline** keeps the pictures per device in
`.dockside/tour/<device>`; **Compare with Baseline** visits again and lists each screen with the share of pixels
that changed, worst first; opening one shows the changes in red. Pixels that move between two pictures taken a
second apart are animation and are ignored. Routes with parameters (`[id]`) are left out and listed; routes that
redirect (guards, `Stack.Protected`) are reported. **Stop** ends a running tour and puts the device back. This is
the JetBrains Previews tab → Screen Tour (`docs/plugin-roadmap-2.md`, item 2).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/preview/ScreenTour.kt` (`@Service`; `Stop`, `plan()`,
  `baselineDir()`, `run(appearances, progress, each)`, `saveBaseline`, `compare`, `visit(route)` with a 10 s
  wait for the router to report the route, `reloadApp()`, pure helpers `redirectSummary`, `movingPixels`, `diff`,
  mask files `<name>-<appearance>.moving.png`).
- Uses: `plugin/src/main/kotlin/dev/dockside/preview/PreviewCapture.kt` (`screen()`, `withoutStatusBar`,
  `thumbnail`, `Comparison { preview, changedShare, diff, baselineMissing, problem }`),
  `plugin/src/main/kotlin/dev/dockside/preview/PreviewService.kt` (closes an open preview first),
  `plugin/src/main/kotlin/dev/dockside/router/RouterService.kt` (`routes`, `current`, `open`, `refresh`),
  `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`displaySnapshot`, `restoreDisplay`,
  `setReduceMotion`, `setAppearance`), `plugin/src/main/kotlin/dev/dockside/device/DeviceManager.kt` (device name
  for the folder), the runtime's `ping` and `dismissErrorOverlays`.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/PreviewsPanel.kt`: popup group **Screen Tour** with **Save
  Baseline** and **Compare with Baseline**, the shared **Stop** action, the results list (double-click shows the
  diff picture), status line ("Saved N pictures of M routes in …; left out (they take parameters): …", "N of M
  screens changed (double-click one to see what changed)").
- Tests: `plugin/src/test/kotlin/dev/dockside/preview/ScreenTourTest.kt`.
- Example: `examples/expo-app/src/app` (routes `index`, `explore`, `tour`, `dev-lab`, `a11y-lab`, `shop/…`,
  `shop/[id]` left out).

## Core work

- `ScreenTour` moves to `core` as a class on `DocksideContext`: `project.basePath` → context root;
  `getInstance(project)` lookups → the context's router, device settings, preview, capture and device manager.
  `java.awt.image.BufferedImage` and `ImageIO` stay (headless JVM).
- `movingPixels`, `diff`, `redirectSummary` are pure already.
- `PreviewCapture.Comparison.diff` is an in-memory image today. For the protocol the daemon writes each diff
  thumbnail to `.dockside/tour/<device>/compare/<name>-<appearance>.diff.png` and returns its path; the webview
  loads it through `webview.asWebviewUri`.
- A tour is long (minutes). It runs as a cancellable job: the request returns when the tour ends; `tour/progress`
  events carry each step; `$/cancelRequest` (or `tour.stop`) cancels it and the `finally` block restores the
  device as today.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `tour.plan` | request | `{}` → `{ routes: string[], skipped: string[] }` |
| `tour.saveBaseline` | request | `{}` → `{ dir, saved: number, routes: number, skipped: string[], problems: [{ label, problem }], redirectSummary? }` |
| `tour.compare` | request | `{}` → `{ results: [{ label, changedShare, diffPath?, baselineMissing, problem? }], redirectSummary? }` |
| `tour.stop` | request | `{}` → `{}` (also stops a preview matrix / baseline if `inspect/component-previews.md` shares the job) |
| `tour/progress` | event | `{ text }` ("Tour: /explore, dark (2 of 6)…") |

## VS Code surface

- In the **Previews** webview view (`inspect/component-previews.md`): a "Screen Tour" menu with Save Baseline and
  Compare with Baseline, the shared Stop button, the results list sorted by changed share, the status line.
- Commands: `dockside.tourSaveBaseline`, `dockside.tourCompare`, `dockside.tourStop`.
- Progress: `vscode.window.withProgress({ location: ProgressLocation.Notification, cancellable: true })` mirrors
  `tour/progress`; Cancel calls `tour.stop`.
- Opening a result: the diff thumbnail shown in the webview's detail pane; a button opens the full baseline PNG
  with `vscode.open` (image preview).
- `localResourceRoots` of the Previews webview includes `<root>/.dockside/tour`.

## Sub-features

- [x] **Plan the tour** (done: `tour.plan` → `{ routes, skipped }`; the confirmation names them; core `ScreenTour` was already in `core`): routes from the router, routes with `[` left out and listed.
  - core: `ScreenTour.plan()`.
  - protocol: `tour.plan`.
  - extension: shown in the confirmation before a run ("6 routes, 1 left out: /shop/[id]").
  - test: core unit test on a router route list.
- [x] **Animations off and app reloaded** (done: core unchanged; checked by hand on iOS after a full tour and after Stop) before the first picture; display settings and route restored after,
      also when stopped.
  - core: `run` with `settings.setReduceMotion(true)`, `reloadApp()`, `restoreDisplay(original)` in
    `NonCancellable`.
  - test: by hand on both platforms; after Stop, appearance and Reduce Motion are back.
- [x] **Visit each route in light and dark mode** (done: progress goes through the shared `preview/task` event, not `tour/progress`) through Expo Router inside the app (not deep links), waiting
      for the router to report it; redirects reported.
  - core: `visit`, `redirectSummary`.
  - protocol: `tour/progress`.
  - test: `ScreenTourTest.kt` for `redirectSummary`.
- [x] **Moving pixels ignored** (done: core unchanged; `ScreenTourTest` runs in `core`): a second picture a second later; mask saved with the baseline.
  - core: `movingPixels`, `.moving.png` masks.
  - test: `ScreenTourTest.kt` on `core`.
- [x] **Save Baseline** (done: `tour.saveBaseline`; the status line is the daemon's `note`) per device in `.dockside/tour/<device>` (folder cleared first).
  - core: `saveBaseline`.
  - protocol: `tour.saveBaseline`.
  - extension: status line with the folder; problems listed.
- [x] **Compare with Baseline** (done: `tour.compare`; diffs of changed screens are written to the daemon's temp folder, not `.dockside`, and shown through the Previews view's image request): changed share per screen, diff picture, missing baseline reported.
  - core: `compare`, `compareStop`, diff thumbnails written to files.
  - protocol: `tour.compare` with `diffPath`.
  - extension: results list worst first; detail shows the diff image.
  - test: contract test with a fake capture source (two fixed images) checks `changedShare` and that `diffPath`
    exists.
- [x] **Red error overlays dismissed** (done: core unchanged) between screens (`dismissErrorOverlays`).
  - core: unchanged.
- [x] **Stop** (done: the shared `preview.stop`; also `dockside.tourStop` and the notification's Cancel): cancels, device put back.
  - protocol: `tour.stop` / `$/cancelRequest`.
  - extension: Stop button and the progress notification's Cancel.

## Depends on

- [../inspect/component-previews.md](../inspect/component-previews.md) (Previews view, `PreviewCapture`, the shared
  Stop).
- [../run-debug/router.md](../run-debug/router.md), [../run-debug/device-settings.md](../run-debug/device-settings.md),
  [../run-debug/device.md](../run-debug/device.md) (frames for capture), [../run-debug/run.md](../run-debug/run.md)
  (reload).
- [../foundations/core-extraction.md](../foundations/core-extraction.md),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md) (long requests, cancellation),
  [../foundations/webview-ui.md](../foundations/webview-ui.md), [../foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`, app run from VS Code:

1. iOS simulator: Previews → Screen Tour → Save Baseline. Progress shows each route in light then dark; at the end
   the status names `.dockside/tour/<device>` and lists `/shop/[id]` as left out. Appearance and Reduce Motion are as
   before the tour.
2. Compare with Baseline without changes: every screen differs by exactly 0%.
3. Edit the title of `src/app/explore.tsx`, Compare again: `/explore` is flagged (about 0.35% on iOS), `/` is not;
   its diff shows the title in red.
4. Start a tour and press Stop half-way: the tour ends and the device is put back.
5. Repeat 1-3 on the Android emulator (about 1% for the `/explore` change).
6. Revert the title edit.

## Settled during the work

- **Methods in the preview domain**: `tour.plan`, `tour.saveBaseline` and `tour.compare` live in `PreviewDomain`
  next to the component previews, and share their one long task: progress is the `preview/task` event, Stop is
  `preview.stop`, and the last results are `preview.results`. No `tour.stop` and no `tour/progress`. Both tour
  methods return `PreviewComparisons` with `kind: "screens"` and a `note`, the status line computed in the daemon
  ("Saved 20 pictures of 10 routes in …; left out (they take parameters): …", "2 of 20 screens changed (open one
  to see what changed)").
- **Results stored before the task ends**: the page reads `preview.results` when the `preview/task` end event
  comes, so the tour result (or the "stopped" result) is stored inside the long task, before that event. Found by
  hand: the page first showed the previous run's note.
- **Runs from commands**: the menu items call `dockside.tourSaveBaseline` / `dockside.tourCompare`, which run
  through the extension's own connection (no 30 s webview timeout) with a notification whose Cancel stops the
  tour. Before a run, a modal names the routes and those left out.
- **No app, no tour**: with no routes (app not running, or no Expo Router), the daemon answers at once with a note
  and leaves the device alone, instead of reloading and waiting 60 s.
- **Diff pictures**: only changed screens get one, written to the daemon's temp folder (deleted on exit) and shown
  in the Previews view's picture pane. Nothing is written under `.dockside` besides the baseline, so no
  `localResourceRoots` change. No button opens the full baseline PNG.
- **Tour menu**: a toolbar button in Previews opens Save Baseline / Compare with Baseline; it closes on a click
  elsewhere or Escape, and the picture pane is drawn above it.

## Acceptance results

1. Done on the iPhone 17 simulator: the confirmation listed 10 routes and `/shop/[id]`, `/shop/order/[id]` left
   out; progress showed each route ("Tour: /dev-lab, dark (3 of 10)…"); the status said "Saved 20 pictures of 10
   routes in …/examples/expo-app/.dockside/tour/iPhone_17; left out (they take parameters): /shop/[id],
   /shop/order/[id]". Appearance (light) and Reduce Motion (0) were as before the tour.
2. Done: "0 of 20 screens changed".
3. Done: with the `/explore` title changed, "2 of 20 screens changed": `/explore` light and dark at 0.69% each,
   every other screen unchanged; the diff shows the title in red.
4. Done: Stop during a Compare ended it ("Stopped. The device's settings were put back."), with the app on `/`,
   light, Reduce Motion 0.
5. Not done (Android emulator).
6. Done: the title edit reverted.

## Gaps, risks, open questions

- **Duration**: settled by running the tour from commands on the extension's connection (see above).
- **Android**: not checked by hand yet (acceptance 5).
- **Headless AWT** in a native-image daemon (see `foundations/daemon-packaging.md`).
