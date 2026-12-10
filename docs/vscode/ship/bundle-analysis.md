# Bundle analysis

**Phase:** P4 · **Status:** done

## Goal

In VS Code, a Bundle view builds the production JavaScript bundle of the app that runs (same entry, platform and
transform options, but minified, `dev=false`, not lazy) together with its index source map, and shows what it is
made of: bytes per package and file, a treemap, heavy packages with lighter alternatives (moment, lodash, core-js,
aws-sdk v2, axios…) and packages installed more than once. This is the JetBrains Bundle tab
(`docs/plugin-roadmap.md`, "Bundle analysis"); the analyzer is pure Kotlin, so the work is a protocol wrapper and a
webview treemap.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/bundle/BundleAnalyzer.kt` (`FileSize`, `PackageSize`
  with `advice` and `copies`, `Analysis { url, totalBytes, unmappedBytes, packages }`, `HEAVY`,
  `productionUrl`, `mapUrl`, `fetch`, `analyze(runningUrl)`, `analyze(url, bundle, mapJson)`, `packageOf`,
  `locate`).
- Kotlin (IDE-bound, thin): `plugin/src/main/kotlin/dev/dockside/bundle/BundleService.kt` (`@Service`,
  `analysis` and `status` StateFlows, gets the running bundle URL with `Scripts.bundleUrl(client)` from
  `plugin/src/main/kotlin/dev/dockside/cdp/Scripts.kt`, an IntelliJ `Logger`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/BundlePanel.kt`: action **Analyze Bundle**, a status line
  ("2.4 MB minified · N packages · X not mapped to a source", or the progress / error text), a squarified
  `Treemap` component above a package list (name, size, share, file count, ⚠ advice, "N copies installed:
  deduplicate (npm dedupe, or align versions)."). Registered as the "Bundle" tab in
  `plugin/src/main/kotlin/dev/dockside/ui/DocksideToolWindowFactory.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/bundle/BundleAnalyzerTest.kt`.

## Core work

- `BundleAnalyzer.kt` moves to `core` unchanged (it uses `java.net.http.HttpClient`, no IntelliJ API).
- `BundleService` becomes a core class on `DocksideContext`: the runtime client comes from the context's
  runtime bridge; the IntelliJ `Logger` becomes the core logger; status messages are the same strings.
- `BundleAnalyzer.fetch/productionUrl/mapUrl/locate` are also used by [security-checks.md](security-checks.md);
  keep them public in `core`.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `bundle.analyze` | request | `{}` → `Analysis \| null` (null: app not running or URL unknown; the reason is in `bundle/status`) |
| `bundle/status` | event | `{ text: string \| null }` ("Building the production bundle (minified, without development code)…", errors) |
| `bundle/analysis` | event | `Analysis`, after each run |

`Analysis` = `{ url, totalBytes, unmappedBytes, packages: [{ name, bytes, copies, advice?, files: [{ path, bytes }] }] }`.

## VS Code surface

- A **Bundle** webview view in the `dockside` container: toolbar button **Analyze Bundle**, status line, a treemap
  (SVG or canvas, squarified layout ported from `BundlePanel.Treemap` to TS) above a package list with advice.
- Command: `dockside.analyzeBundle`.
- Click a package in the list or the treemap: shows its files; a file that lies in the project (not in
  `node_modules`) opens with `showTextDocument` (new compared with JetBrains, cheap to add; optional).
- Theming: treemap colours from VS Code theme CSS variables (`foundations/webview-ui.md`).

## Sub-features

- [x] **Build the production bundle of the running app** (done: `bundle.analyze` runs the core `BundleService`
      unchanged; `dockside.analyzeBundle` shows the tab and runs it; the daemon test checks "Run the app first"
      as the result's `status` and as the `bundle/status` event): same entry, platform and transform options; drops
      `dev`, `minify`, `lazy`, `inlineSourceMap`, `excludeSource`, `sourcePaths`, `transform.bytecode`,
      `modulesOnly`, `runModule`, `unstable_transformProfile`; works with Expo's `entry.bundle//&platform=…` URLs.
  - core: `BundleAnalyzer.productionUrl`, `mapUrl`, `fetch`; `Scripts.bundleUrl` from the runtime.
  - protocol: `bundle.analyze`, `bundle/status`.
  - extension: `dockside.analyzeBundle`; "Run the app first: …" when no runtime is connected.
  - test: `BundleAnalyzerTest.kt` on `core` (URL cases).
- [x] **Bytes per file and package from the source map** (done: core unchanged; the wire form keeps the first
      200 files per package, sums the rest into `more`, and makes paths relative to the project root) (pnpm and nested `node_modules` paths, scoped
      packages, the app's own folders), unmapped bytes reported.
  - core: `analyze(url, bundle, mapJson)`, `packageOf`, `locate`.
  - test: existing unit tests; contract test on a recorded bundle + map.
- [x] **Treemap** (done: absolutely positioned divs from a squarified `layout` in `src/bundle/bundle.ts`, the 60
      largest packages; unit test on areas, bounds and overlap): packages as rectangles sized by bytes.
  - extension: squarified layout in the webview; tooltip with name, size and share; labels only where they fit.
  - test: webview unit test that the rectangles' areas match the byte shares.
- [x] **Package list** (done: rows expand to their files; a project file opens on double-click or Enter through
      `dockside.openBundleFile`; `node_modules` files do not open; not virtualized, 79 packages render at once):
      size, share, file count, sorted by size.
  - extension: virtualized list (`foundations/webview-ui.md`).
- [x] **Heavy packages with alternatives** (done: ⚠ line from `advice`) (`HEAVY` table).
  - core: unchanged.
  - extension: ⚠ line under the package.
- [x] **Duplicate installs** (done: ⚠ "N copies installed: deduplicate …" line): `copies > 1` with the deduplicate hint.
  - core: unchanged.
  - extension: ⚠ line.
- [x] **Errors** (done: the core text arrives as the result's `status` and in `bundle/status`; not run with Metro
      stopped): build failure shows "The bundle could not be analyzed: … (from <url>)".
  - core: same text in `bundle/status`.
  - test: contract test with Metro stopped.

## Depends on

- [../run-debug/run.md](../run-debug/run.md) (Metro and the app running) and
  [../run-debug/device.md](../run-debug/device.md).
- Runtime bridge in `core` (see [../foundations/core-extraction.md](../foundations/core-extraction.md)).
- [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md),
  [../foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`:

1. Run the app on the iOS simulator from VS Code. Bundle → Analyze Bundle. The status line shows the build, then
   about 2.4 MB minified; react-native-reanimated is the largest package (about 625 KB); the lab files appear under
   the app's own package.
2. Same on the Android emulator: about 2.5 MB.
3. The treemap's largest rectangle is react-native-reanimated; hovering shows its size.
4. Stop the app and Analyze Bundle: "Run the app first…".
5. Compare with the JetBrains Bundle tab on the same checkout and platform: same totals and package order.

## Settled during the work

- **Core unchanged**: `BundleService` and `BundleAnalyzer` were already in `core`; the work is
  `BundleProtocol.kt`, `BundleDomain.kt` and the webview.
- **`bundle.analyze` returns `{ analysis?, status? }`** instead of `Analysis | null`: when there is no analysis the
  reason comes with the reply, so the caller needs no event. **`bundle.get`** was added: the last analysis and
  the current status, for a webview that opens after the run.
- **Payload**: at most 200 files per package (`BundleProtocol.FILES`), the rest summed into `more { count, bytes }`;
  `fileCount` is the full count. Paths are relative to the project root (`node_modules/…`, `src/app/…`).
- **Status event race**: the status collector starts after the first status may already be set ("Run the app
  first" is set at once), so `drop(1)` lost it; the domain now skips only an initial `null`.
- **Treemap in HTML**: absolutely positioned divs over a ResizeObserver, not SVG or canvas; labels only where a cell
  is over 40×16 px; title tooltip "name: size (share)"; the app's own code and packages with a warning get their
  own colours from the theme.
- **Opening files**: the extension decides (`projectFile`): relative paths join the root; `node_modules`,
  virtual (`\0…`, `__prelude__`, `[…]`) and outside paths do not open.
- **No run on first show**: the production build is heavy, as in JetBrains; the tab says how to start it.

## Acceptance results

1. Done, with a difference in size: on the iPhone 17 simulator, run from VS Code, Analyze Bundle gave
   "7.2 MB minified · 79 packages · 1.5 MB not mapped to a source", react-native-reanimated largest (1.2 MB),
   then react-native (1.1 MB) and expo-router (1.0 MB); "(app)" holds 35 files (`src/app/a11y-lab.tsx`,
   `src/app/dev-lab.tsx`, …). The size is not the expected 2.4 MB because the bundle is not minified: the app
   loads `.expo/.virtual-metro-entry.bundle?platform=ios&dev=true&…&app=…` without `transform.engine=hermes`,
   and Expo's Metro minifies only with it (the same production URL with it is 3.1 MB in 2,072 lines; without,
   7.5 MB in 198,707 lines). This is in core's `productionUrl`, shared with JetBrains; see the gaps.
2. Not done (Android emulator).
3. Done: the largest rectangle is react-native-reanimated; clicking "(app)" in the list highlights its cell;
   double-clicking `src/app/explore.tsx` opens it.
4. Done by the integration check "analyzes the production bundle, or says to run the app first" (no app running:
   "Run the app first: the analysis builds the bundle it loads, for production."), not by hand.
5. Not done (WebStorm is in use).

## Gaps, risks, open questions

- **Unminified production bundle on Expo**: `BundleAnalyzer.productionUrl` keeps the running URL's options and adds
  `minify=true`, but Expo's Metro minifies only when `transform.engine=hermes` is in the URL, and the app's own
  URL does not carry it. Fix in core (add `transform.engine=hermes` when the app runs Hermes), which changes the
  JetBrains tab too.

- **Metro load**: the production build can take tens of seconds on a large app and runs on the developer's
  Metro; the request has no timeout on the extension side and no cancellation yet (`$/cancelRequest`, see
  `foundations/daemon-protocol.md`); a second Analyze while one runs is ignored.
- **Payload size**: capped at 200 files per package; `bundle.files { package }` stays possible if the rest is
  needed.
- **Treemap in a webview**: the 60 largest packages are drawn; the rest are only in the list.
- Opening a file from a package is new behaviour; keep it out of parity scope if it causes confusion with
  `node_modules` paths.
