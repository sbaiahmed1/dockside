# Bundle analysis

**Phase:** P4 · **Status:** not started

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

- [ ] **Build the production bundle of the running app**: same entry, platform and transform options; drops
      `dev`, `minify`, `lazy`, `inlineSourceMap`, `excludeSource`, `sourcePaths`, `transform.bytecode`,
      `modulesOnly`, `runModule`, `unstable_transformProfile`; works with Expo's `entry.bundle//&platform=…` URLs.
  - core: `BundleAnalyzer.productionUrl`, `mapUrl`, `fetch`; `Scripts.bundleUrl` from the runtime.
  - protocol: `bundle.analyze`, `bundle/status`.
  - extension: `dockside.analyzeBundle`; "Run the app first: …" when no runtime is connected.
  - test: `BundleAnalyzerTest.kt` on `core` (URL cases).
- [ ] **Bytes per file and package from the source map** (pnpm and nested `node_modules` paths, scoped
      packages, the app's own folders), unmapped bytes reported.
  - core: `analyze(url, bundle, mapJson)`, `packageOf`, `locate`.
  - test: existing unit tests; contract test on a recorded bundle + map.
- [ ] **Treemap**: packages as rectangles sized by bytes.
  - extension: squarified layout in the webview; tooltip with name, size and share; labels only where they fit.
  - test: webview unit test that the rectangles' areas match the byte shares.
- [ ] **Package list**: size, share, file count, sorted by size.
  - extension: virtualized list (`foundations/webview-ui.md`).
- [ ] **Heavy packages with alternatives** (`HEAVY` table).
  - core: unchanged.
  - extension: ⚠ line under the package.
- [ ] **Duplicate installs**: `copies > 1` with the deduplicate hint.
  - core: unchanged.
  - extension: ⚠ line.
- [ ] **Errors**: build failure shows "The bundle could not be analyzed: … (from <url>)".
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

## Gaps, risks, open questions

- **Metro load**: the production build can take tens of seconds on a large app and runs on the developer's
  Metro; the request needs a long timeout and JSON-RPC cancellation (`$/cancelRequest`, see
  `foundations/daemon-protocol.md`).
- **Payload size**: thousands of files per analysis; fine as JSON, but measure. Files can be fetched lazily per
  package if needed (`bundle.files { package }`).
- **Treemap in a webview** with a few hundred packages: SVG is enough; check rendering time in the webview.
- Opening a file from a package is new behaviour; keep it out of parity scope if it causes confusion with
  `node_modules` paths.
