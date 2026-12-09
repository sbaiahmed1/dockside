# Performance

**Phase:** P3 · **Status:** done

## Goal

In VS Code, a Performance view graphs the running app every second: JS and UI frames a second, the longest JS
frame and janky UI frames, the app process's CPU, memory and the Hermes heap. Below the graphs, tabs list slow
commits (over 16 ms) with their slowest components, a render profile (each component's renders, time and why it
re-rendered), heap growth between a baseline and a comparison (with the chain of references and the function
that keeps the objects), startup time per launch with a regression mark, and the CPU flame graph
([cpu-profiler.md](cpu-profiler.md)). **Show Re-renders** outlines components on the device as they re-render.
Double-clicking a component, a leak or a function opens its code. This is the JetBrains Performance tab
(`docs/plugin-roadmap.md` §1: performance monitor, React profiler, memory leaks, startup time) with the charts
and lists rebuilt in a webview.

## JetBrains reference

- Kotlin:
  - `plugin/src/main/kotlin/dev/dockside/perf/PerformanceService.kt`: `PerfPoint`, `SlowCommit`,
    `PerformanceService.start()` / `stop()` / `clear()`, `loop()` (runtime `perfStart`, `perfSamples { since }`
    every second, 600 points and 200 slow commits kept), `startProfile()` / `stopProfile()` (runtime
    `profileStart` / `profileStop`), `takeHeapSnapshot()` (CDP `HeapProfiler.enable`, `collectGarbage`,
    `takeHeapSnapshot`, chunks), `heapBaseline()`, `heapCompare(limit)` (`Growth`, retainer paths for the 8 largest
    groups, closure site symbolicated), `parseProfile`, `parseSlow`; `ProfiledComponent`, `RenderProfile`,
    `NativeSample`, `ProcessSampler` (iOS simulator: `ps` on the Mac process; Android: `/proc/<pid>/stat`,
    `VmRSS`, `dumpsys gfxinfo` through adb).
  - `plugin/src/main/kotlin/dev/dockside/perf/HeapSnapshot.kt` (pure parser: `parse`, `newSince`, `retainerPath`,
    `retainerNodes`, `group`, `isClosure`).
  - `plugin/src/main/kotlin/dev/dockside/perf/StartupService.kt`: `Run` (native, bundle, screen, total, app ms),
    `measureAfterLaunch()` (runtime `startupTiming` after `AppRunner.launchedAt`), history of 50 in
    `PropertiesComponent` key `dockside.startup.history`, `fromTiming`, `comparedWithBefore` (median of the five
    before on the same device).
  - `plugin/src/main/kotlin/dev/dockside/renders/RenderOutlineService.kt`: `RenderOutline`, `setEnabled(on)`
    (runtime `setRenderOutlines`, re-sent on reconnect), runtime message `renders`, `visible(now)` (fading).
- runtime-js: `runtime-js/src/perf.ts` (`PerfMonitor`, `RenderProfiler`, `renderReason`, `startupTiming`;
  handlers `perfStart`, `perfStop`, `perfSamples`, `profileStart`, `profileStop`, `startupTiming`),
  `runtime-js/src/renders.ts` (`setRenderOutlines`, sends `renders` messages).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/PerformancePanel.kt`: toolbar `DocksidePerformance` with **Record**,
  **Stop**, **Profile Renders** / **Stop Profiling**, **Profile CPU**, **Open CPU Profile…**, **Take Heap Baseline**,
  **Compare Heap**, **Clear**; four `Chart`s ("JS frames/s" + "UI frames/s", "Longest JS frame ms" + "Janky UI
  frames %", "CPU % (app process)", "Memory MB" + "JS heap MB"; last 120 points); tabs **Slow commits**,
  **Renders**, **Memory**, **Startup**, **CPU**. Render outlines: toggle **Show Re-renders** and
  `installRenderOutlines()` in `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt`.
- Opening code: `InspectorService.location(site)` + `open` in `plugin/src/main/kotlin/dev/dockside/inspector/InspectorService.kt`.
- MCP: `rn_performance` and `rn_memory` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/perf/HeapSnapshotTest.kt`, `plugin/src/test/kotlin/dev/dockside/perf/StartupServiceTest.kt`,
  `runtime-js/test/perf.test.ts`, `runtime-js/test/renders.test.ts`.

## Core work

- Move `perf/PerformanceService.kt`, `perf/HeapSnapshot.kt` (already pure), `perf/StartupService.kt` and
  `renders/RenderOutlineService.kt` into `core`. Replace `@Service` + `Project` with `DocksideContext`.
- `StartupService` keeps its history in `PropertiesComponent`: replace with the core per-project key-value store
  from `foundations/core-extraction.md` (in the daemon, a JSON file in the extension's workspace storage; the
  JetBrains plugin keeps `PropertiesComponent` behind the same interface so existing history is kept).
- Component sites (`SlowCommit.Component.site`, `ProfiledComponent.site`) are raw JSON from the fiber; they are
  resolved on demand (symbolication is slow), so the protocol carries them as an opaque `site` and offers
  `perf.locate`. Heap growth sites are already symbolicated in `heapCompare`.
- `RenderOutlineService.visible()` fades outlines by time on the IDE side; in VS Code the daemon forwards each
  `renders` message as an event and the device webview fades them itself.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `perf.start` / `perf.stop` / `perf.clear` | request | `{}` → `{}` |
| `perf.snapshot` | request | `{}` → `{ running: boolean, profiling: boolean, points: PerfPoint[], slow: SlowCommit[] }` (for a view opened later) |
| `perf/points` | event | `{ points: PerfPoint[] }` (new points, about once a second while recording) |
| `perf/slow` | event | `{ commits: SlowCommit[] }` (new slow commits) |
| `perf/state` | event | `{ running: boolean, profiling: boolean }` |
| `perf.startRenderProfile` | request | `{}` → `{ ok: boolean }` |
| `perf.stopRenderProfile` | request | `{}` → `RenderProfile \| null` |
| `perf.locate` | request | `{ site: object }` → `SourceLocation \| null` (as `InspectorService.location`) |
| `memory.baseline` | request | `{}` → `{ ok: boolean }` |
| `memory.compare` | request | `{ limit?: number }` → `{ growth: Growth[] \| null, summary?: string }` (null: no baseline or no snapshot) |
| `startup.list` | request | `{}` → `{ runs: (StartupRun & { ratio: number \| null })[] }` |
| `startup/run` | event | `StartupRun & { ratio: number \| null }` (after each launch from Dockside) |
| `renders.setOutlines` | request | `{ on: boolean }` → `{}` |
| `renders/outlines` | event | `{ root: { width, height }, items: { x, y, width, height, name, count }[] }` (normalized rects) |

Shapes: `PerfPoint` = `{ time, jsFps?, jsLoad?, heapMb?, longestFrameMs?, uiFps?, jank?, cpu?, memoryMb? }`;
`SlowCommit` = `{ time, ms, components: { id, name, ms, site? }[] }`; `RenderProfile` = `{ seconds, commits,
components: { id, name, renders, totalMs, maxMs, reasons: Record<string, number>, site? }[] }`; `Growth` =
`{ group, count, bytes, path?: string[], site?: SourceLocation }`; `StartupRun` = `{ time, device, nativeMs?,
bundleMs?, screenMs?, totalMs?, appMs? }`.

## VS Code surface

- A **Performance** webview view in the `dockside` container: four line charts on `<canvas>` (2 × 2 grid, last
  120 points, two series each where JetBrains has two, values in the title), then tabs **Slow commits**,
  **Renders**, **Memory**, **Startup**, **CPU** (the CPU tab is [cpu-profiler.md](cpu-profiler.md)). Chart colours
  from theme variables (`--vscode-charts-blue`, `--vscode-charts-orange`).
- Commands (view title and palette): `dockside.startPerformanceRecording` / `dockside.stopPerformanceRecording`
  (context key `dockside.perfRunning`), `dockside.profileRenders` / `dockside.stopRenderProfile` (context key
  `dockside.renderProfiling`), `dockside.takeHeapBaseline`, `dockside.compareHeap`, `dockside.clearPerformance`,
  `dockside.toggleRenderOutlines` (also on the device view's toolbar, see [../run-debug/device.md](../run-debug/device.md)).
- Webview → extension: `locate { site, name }` (extension calls `perf.locate`, then opens) and
  `openLocation { file, line, column }` → `vscode.window.showTextDocument` with a `Range` selection.
- No settings.

## Sub-features

- [x] **Performance monitor**: sample every second while recording; JS frames/s, JS load, longest JS frame,
      Hermes heap from the runtime; process CPU and memory from the device (iOS simulator `ps`; Android `/proc`);
      Android UI frames/s and janky share from `gfxinfo`.
  - core: `PerformanceService.loop()` and `ProcessSampler` in `core` (they already use core `DeviceManager` and
    `Adb`).
  - protocol: `perf.start`, `perf.stop`, `perf.clear`, `perf.snapshot`, `perf/points`, `perf/state`.
  - extension: four canvas charts; **Record** / **Stop** / **Clear**.
  - test: `runtime-js/test/perf.test.ts`; core test of `loop` with a fake bridge (points appended, 600 kept);
    webview unit test of chart scaling (fixed 60 / 100 tops, data-driven otherwise).
  - done: `PerfDomain` sends only the new points (`perf/points`, with `reset` after **Clear**); the view keeps 600
    and draws the last 120. A point with only the device's numbers (the runtime did not answer that second) now keeps
    CPU and memory in their own fields (`PerformanceService.nativePoint`), and lines join over missing values.
- [x] **Slow commits**: commits over 16 ms with their slowest components ("10:42:07 120 ms SlowList 118.2 ms ·
      …"); double-click opens the slowest component that has a site.
  - core: `parseSlow`; `perf.locate` wraps `InspectorService.location`.
  - protocol: `perf/slow`, `perf.locate`.
  - extension: virtualized list, newest first; double-click → `locate`.
  - test: core test of `parseSlow`; `@vscode/test-electron` test that a located site opens the file.
  - done: `perf.openSite { site, name }` resolves and opens in one call (no `perf.locate`); the list is not
    virtualized (200 at most).
- [x] **React render profile**: **Profile Renders**, use the app, **Stop Profiling**: each component's renders,
      total and max ms, and reasons ("mount", "props: name", "props: name (new object, same value)", "hook n",
      "context", "parent") with counts; double-click opens it.
  - core: `startProfile` / `stopProfile`, `parseProfile`.
  - protocol: `perf.startRenderProfile`, `perf.stopRenderProfile`, `perf/state.profiling`.
  - extension: the **Renders** tab, two-line rows.
  - test: `runtime-js/test/perf.test.ts` (`renderReason`); core test of `parseProfile`.
  - done: `perf.stopRenderProfile` returns `{ profile?, error? }`; every profile is also sent as `perf/profile`,
    so one taken by `rn_performance` shows too.
- [x] **Memory leaks**: **Take Heap Baseline**, use the app, **Compare Heap**: groups created since the baseline
      and still alive (by constructor), "+N objects · K KB", the chain of references ("held by: …") for the 8
      largest, and the function that keeps them; double-click opens that function.
  - core: `heapBaseline`, `heapCompare`, `HeapSnapshot` (parsing stays in the daemon; only `Growth` crosses).
  - protocol: `memory.baseline`, `memory.compare`.
  - extension: the **Memory** tab; progress notification while the snapshot is taken (it can take tens of
    seconds).
  - test: `HeapSnapshotTest.kt` in `core`.
  - done: `memory.compare` refuses without a baseline ("Take a heap baseline first."); results are also sent as
    `memory/growth`.
- [x] **Startup time**: each launch from Dockside split into native start, runtime and bundle load, and app code
      to the first screen; total; "⚠ N% slower than before" over 20%, "N% faster" under −20%; 50 kept per project.
  - core: `StartupService` with the core key-value store; `measureAfterLaunch` on runtime connect.
  - protocol: `startup.list`, `startup/run`.
  - extension: the **Startup** tab, newest first; the warning in `--vscode-errorForeground`.
  - test: `StartupServiceTest.kt` in `core`; core test that history survives a daemon restart.
  - done: history in the core key-value store (`StartupService.record`, 50 kept), tested over a fresh service on the
    same store.
- [x] **Show Re-renders on the device**: outline components as they re-render with their render counts; kept on
      across reloads.
  - core: `RenderOutlineService.setEnabled`; forward runtime `renders` messages.
  - protocol: `renders.setOutlines`, `renders/outlines`.
  - extension: `dockside.toggleRenderOutlines`; the device webview's overlay draws the rects in the outline
    colour (#E56A1F light, #F08A4B dark) and fades them.
  - test: `runtime-js/test/renders.test.ts`; screenshot test of the device overlay with a recorded payload.
  - done: on/off travels in `perf/state.outlines`; the device toolbar's **Show Re-renders…** button and the
    command toggle it. No screenshot test: the integration check reads the outlines the daemon sends.
- [x] **MCP tools `rn_performance` and `rn_memory`** keep working when VS Code hosts the daemon.
  - done: unchanged (they call the core services); their results reach the view through the events above.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (key-value store, `runtime`, `device`),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [../foundations/webview-ui.md](../foundations/webview-ui.md)
  (canvas charts, tabs, lists), [../foundations/editor-integration.md](../foundations/editor-integration.md),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/device.md](../run-debug/device.md) (overlay layer for render outlines), [../run-debug/run.md](../run-debug/run.md)
  (launch time for startup), [cpu-profiler.md](cpu-profiler.md) (CPU tab).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator (labs in `src/app/dev-lab.tsx`, shown
through their previews, see [../inspect/component-previews.md](../inspect/component-previews.md)):

1. PerfLab (also the `/dev-lab` route): **Record**, scroll the SlowList. The JS frames chart drops, "Longest JS
   frame" shows ~120 ms stalls, Slow commits lists SlowList; double-click opens it. Android also shows UI frames
   and jank.
2. ProfileLab: **Profile Renders**, tap its buttons, **Stop Profiling**: Counter re-renders for its count, Label
   for a re-made style object, Clock for its state hook, the memoized Footer not at all.
3. LeakLab: **Take Heap Baseline**, mount it three times, **Compare Heap**: 1500 LeakedItem objects, kept by the
   listener in `dev-lab.tsx`; double-click opens it.
4. Run the app twice from VS Code: Startup lists both with the three parts; the second compares with the first.
5. **Show Re-renders**: outlines with counts appear on the device when ProfileLab's counter changes, and stay on
   after a JS reload.

## Settled during the work

- Performance is the **Performance** tab of the Dockside panel (Data group) that the CPU profiler started, not a
  view of its own. Its toolbar holds **Record** / **Stop**, **Profile Renders** / **Stop Profiling**, **Profile
  CPU**, **Open CPU Profile…**, **Take Heap Baseline**, **Compare Heap** and **Clear**; the commands are also in
  the Command Palette, switched by `dockside.perfRunning`, `dockside.renderProfiling` and
  `dockside.renderOutlines`.
- The methods live in `PerfDomain` and `PerfProtocol.kt` (`perf.*`, `memory.*`, `startup.*`, `renders.*`).
  Changes from the table above: `perf.openSite` instead of `perf.locate`; new events `perf/profile` and
  `memory/growth`; `perf/state` also carries `outlines`; `perf/points` and `perf/slow` carry only what is new, with
  `reset: true` when the lists were cleared; results with a failure are `{ …?, error? }`.
- `renders/outlines` carries `{ items }` with rects already normalized; each outline is named after its box, so an
  inner `Text` can name the outline of the component around it (as in JetBrains).
- `StartupService` is created when the domain starts, so it measures launches even if the view was never opened.
  Its history is in the daemon's key-value file; JetBrains history in `PropertiesComponent` is not carried over.
- A heap compare with js-debug attached found no script names (js-debug stops the debugger replaying
  `scriptParsed`), so growth had no site. `heapCompare` now falls back to the bundle URL for scripts it does not
  know. This runs in JetBrains too, only where the lookup already failed.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "records PerfLab, profiles ProfileLab, finds what LeakLab keeps,
  times the launches and outlines re-renders"): iOS (iPhone 17) 41 passed, 0 failed; Android
  (Medium_Phone_API_37.0) 41 passed, 0 failed.
  - Step 1: iOS longest JS frame 124 ms, SlowList 119.9 ms, CPU 10%, 735 MB, heap 36 MB; Android longest JS frame
    139 ms, SlowList 120 ms, UI frames sampled, CPU 8%, 678 MB. `perf.openSite` opens `dev-lab.tsx`.
  - Step 2 (iOS): 8 commits in 3.5 s; Counter "props: count", Label "new object, same value", Clock "hook 1", no
    Footer.
  - Step 3: LeakedItem +1500 (iOS 117 KB, Android 59 KB), kept at `dev-lab.tsx:107`.
  - Step 4: two launches each; iOS last 2196 ms (native 1979, bundle 65, screen 152), compared ×1.15; Android last
    3271 ms (native 2634, bundle 136, screen 501), ×0.72.
  - Step 5: outlines arrive for View, Text and Clock.
- **By hand** (iOS, dark theme, VS Code 1.149.1): Record on `/dev-lab` fills the four charts in the theme's blue
  and orange; Slow commits lists SlowList every 1.5 s, and a double-click opens `dev-lab.tsx` at `<SlowList>`. This
  found the two chart bugs fixed above (device CPU and memory missing, lines drawn as dots). Renders after 4 s
  lists SlowList "props: tick ×2" and Text "props: style (new object, same value)". Startup shows both launches
  with their three parts. **Show Re-renders** draws named outlines with counts on the device, and they fade.

## Gaps, risks, open questions

- The JetBrains plugin's own tests (`:plugin:test`) and a runIde check were not run for this change (WebStorm was
  open); `:plugin:compileKotlin` and the core tests pass. The core changes it shares: `nativePoint`,
  `hasBaseline`, `StartupService.record` and the bundle fallback.
- Only the dark theme was checked by hand; the chart colours come from `--vscode-charts-*` (present in the
  webview) with fixed fallbacks.
- On a static screen Android reports 0 UI frames/s (no frames drawn), which reads as a drop.
- When **Show Re-renders** is turned on, screens still mounted under the current one (the Home tab under
  `/dev-lab`) are outlined too, as in JetBrains.
- A heap snapshot of a large app is hundreds of MB of JSON parsed in the daemon: the daemon's heap size
  (`-Xmx`) has to allow it (see `foundations/daemon-packaging.md`).
- Startup history moves from `PropertiesComponent` to a file: JetBrains users switching to VS Code start with an
  empty history unless the store reads the old key (decide in `foundations/core-extraction.md`).
