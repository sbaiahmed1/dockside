# Screen tour

**Phase:** P4 · **Status:** not started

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

- [ ] **Plan the tour**: routes from the router, routes with `[` left out and listed.
  - core: `ScreenTour.plan()`.
  - protocol: `tour.plan`.
  - extension: shown in the confirmation before a run ("6 routes, 1 left out: /shop/[id]").
  - test: core unit test on a router route list.
- [ ] **Animations off and app reloaded** before the first picture; display settings and route restored after,
      also when stopped.
  - core: `run` with `settings.setReduceMotion(true)`, `reloadApp()`, `restoreDisplay(original)` in
    `NonCancellable`.
  - test: by hand on both platforms; after Stop, appearance and Reduce Motion are back.
- [ ] **Visit each route in light and dark mode** through Expo Router inside the app (not deep links), waiting
      for the router to report it; redirects reported.
  - core: `visit`, `redirectSummary`.
  - protocol: `tour/progress`.
  - test: `ScreenTourTest.kt` for `redirectSummary`.
- [ ] **Moving pixels ignored**: a second picture a second later; mask saved with the baseline.
  - core: `movingPixels`, `.moving.png` masks.
  - test: `ScreenTourTest.kt` on `core`.
- [ ] **Save Baseline** per device in `.dockside/tour/<device>` (folder cleared first).
  - core: `saveBaseline`.
  - protocol: `tour.saveBaseline`.
  - extension: status line with the folder; problems listed.
- [ ] **Compare with Baseline**: changed share per screen, diff picture, missing baseline reported.
  - core: `compare`, `compareStop`, diff thumbnails written to files.
  - protocol: `tour.compare` with `diffPath`.
  - extension: results list worst first; detail shows the diff image.
  - test: contract test with a fake capture source (two fixed images) checks `changedShare` and that `diffPath`
    exists.
- [ ] **Red error overlays dismissed** between screens (`dismissErrorOverlays`).
  - core: unchanged.
- [ ] **Stop**: cancels, device put back.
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

## Gaps, risks, open questions

- **Duration and the extension host**: tours take minutes; the request must not hit a default JSON-RPC timeout.
  Agree on "no timeout, cancellable" for this kind of request in `foundations/daemon-protocol.md`.
- **Images over the protocol**: writing diff thumbnails to `.dockside` is simple, but leaves files behind; clear
  `compare/` at the start of each comparison.
- **Webview image access**: loading from the workspace's `.dockside` needs that folder in `localResourceRoots`;
  not verified for multi-root workspaces where the app is not the first folder.
- **Headless AWT** in a native-image daemon (see `foundations/daemon-packaging.md`).
