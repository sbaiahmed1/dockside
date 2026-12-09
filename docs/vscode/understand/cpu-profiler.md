# CPU profiler

**Phase:** P3 · **Status:** done

## Goal

In VS Code, the Performance view's CPU tab samples where the app's JavaScript thread (Hermes) spends its time:
**Profile CPU**, use the app, stop, and a flame graph shows each function's time with what it called, coloured by
origin (your code, React Native, React, other libraries, the engine, the garbage collector). Below it, functions
by self time. Click a bar to zoom into it, double-click a bar or a function to open its source mapped through
Metro's source maps. **Open CPU Profile…** opens a `.cpuprofile` saved by Dockside or Chrome DevTools, and
**Show File** reveals the saved profile. Same as the JetBrains CPU tab; the flame graph moves to a canvas in a
webview. The same profile feeds the Timeline's JS lane ([timeline.md](timeline.md)).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/perf/CpuProfiler.kt`:
  - pure model and analysis: `CpuFrame` (`synthetic`, `isRoot`, `ours`, `library`, `label`, `where`), `CpuNode`,
    `CpuFunction`, `CpuSpan`, `BusyStretch`, `CpuProfile` (`durationMs`, `root`, `functions`, `file`, `spans`,
    `busy`, `wallStart`, `busyMs`), `CpuProfile.parse`, `timeline(samples)`, `busyStretches(samples)`;
    companion `describe(profile, limit)`, `byPackage(root)`, `hottest(root, count)`.
  - service (`@Service`): `CpuProfiler.start()` (CDP `Profiler.enable`, `Profiler.setSamplingInterval` 1000 µs,
    `Profiler.start`), `stop()` (`Profiler.stop`, 120 s timeout), `profileFor(millis)`, `load(file)`,
    `analyze` (script URLs from `Scripts.list`, symbolication through `RuntimeBridge.symbolicator` in chunks of 400,
    up to 8000 frames, retried one column right for Hermes), `save(raw)` (keeps 20 under
    `PathManager.getSystemPath()/dockside/cpu-profiles/<project hash>`); StateFlows `recording`, `profile`, `error`.
- CDP helpers: `plugin/src/main/kotlin/dev/dockside/cdp/Scripts.kt`, `plugin/src/main/kotlin/dev/dockside/cdp/Symbolicator.kt`.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/FlameGraph.kt` (`FlameGraph`: click zooms, click above zooms out,
  double-click opens, hover brightens, faded ancestors, tooltip with self / total ms; `cpuColor(frame)`),
  `plugin/src/main/kotlin/dev/dockside/ui/PerformancePanel.kt` (actions **Profile CPU** / **Stop CPU Profile**,
  **Open CPU Profile…**; `cpuPanel()`: status line, **Whole Profile** and **Show File** buttons, the flame graph over
  the functions list, top 300 without `(idle)`, "Hermes" / "bundle line N" / "library · file:line").
- MCP: `rn_cpu_profile` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt` (`profileFor`, `describe`).
- Tests: `plugin/src/test/kotlin/dev/dockside/perf/CpuProfileTest.kt`.

## Core work

- Move `perf/CpuProfiler.kt` into `core`. The model and analysis half is already pure. The service half needs:
  `@Service` + `Project` → `DocksideContext`; `logger<…>()` → core logger; `PathManager.getSystemPath()` +
  `project.locationHash` → the context's data directory (the extension passes `ExtensionContext.storageUri` or
  `globalStorageUri` to the daemon at start, see `foundations/core-extraction.md`).
- Split colour from category: core computes `kind` per frame (`gc`, `engine`, `ours`, `react-native`, `react`,
  `library`, `other`, the branches of `cpuColor`), the JetBrains `FlameGraph` and the webview map `kind` to colours.
- Profiles can have tens of thousands of nodes. Send a flattened tree with a frame table, not nested JSON:

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `cpu.start` | request | `{}` → `{ ok: boolean, error?: string }` ("The app is not connected. Run it first." / "… Profiling needs Hermes.") |
| `cpu.stop` | request | `{}` → `{ ok: boolean, error?: string }` (added with the Timeline; the view then reads `cpu.current`) |
| `cpu.getState` | request | `{}` → `{ recording: boolean, error?: string }` (added with the Timeline) |
| `cpu.profileFor` | request | `{ millis: number }` → `CpuProfileView \| null` |
| `cpu.load` | request | `{ path: string }` → `CpuProfileView \| null` ("x is not a CPU profile.") |
| `cpu.current` | request | `{}` → `CpuProfileView \| null` |
| `cpu/state` | event | `{ recording: boolean, error?: string }` |
| `cpu/profile` | event | `{ hasProfile: boolean }` (a profile made by another client, e.g. `rn_cpu_profile`; the view then calls `cpu.current`) |

`CpuProfileView` = `{ durationMs: number, busyMs: number, file?: string, wallStart?: number,
frames: CpuFrameInfo[], nodes: { frame: number, parent: number, selfMs: number, totalMs: number }[],
functions: { frame: number, selfMs: number, totalMs: number }[], spans: …, busy: { startMs, endMs, top?: number,
ours?: number }[] }`, where `CpuFrameInfo` = `{ name: string, label: string, file: string, line: number,
column: number, kind: string, library?: string, where: string }` and `nodes[0]` is the root (`parent: -1`).

## VS Code surface

- The **CPU** tab of the Performance webview view ([performance.md](performance.md)): status line, **Whole
  Profile**, **Show File**, the flame graph (canvas) over the functions list (virtualized).
- Flame graph on a `<canvas>`: rows top-down from the root as in `FlameGraph.paintComponent` (bar width ∝
  `totalMs`, label clipped to the bar, faded path above the zoomed node, hovered bar brighter), redrawn with
  `devicePixelRatio`. Colours: light and dark pairs from `cpuColor`, picked by the webview body class
  (`vscode-light`, `vscode-dark`, `vscode-high-contrast`).
- Commands: `dockside.startCpuProfile` / `dockside.stopCpuProfile` (one toggle in the view title through a
  `dockside.cpuRecording` context key), `dockside.openCpuProfile` (`vscode.window.showOpenDialog` with filter
  `{ "CPU profile": ["cpuprofile", "json"] }`), `dockside.revealCpuProfile`.
- Webview → extension: `openLocation { file, line, column }` →
  `vscode.window.showTextDocument(vscode.Uri.file(file), { selection: new vscode.Range(line - 1, column, line - 1, column) })`,
  only for frames whose file is a local path (not empty, not `http…`).

## Sub-features

- [x] **Start and stop sampling on Hermes**: 1 ms sampling where supported; clear errors when the app is not
      connected or the engine refuses.
  - core: `CpuProfiler.start()` / `stop()` on the core `RuntimeBridge` CDP client.
  - protocol: `cpu.start`, `cpu.stop`, `cpu/state`.
  - extension: the toggle command; status "Profiling… use the app, then press Stop CPU Profile."
  - test: core test with a fake CDP client that returns a recorded profile.
  - done: `CpuDomain` (`cpu.start`, `cpu.stop`, `cpu.getState`, `cpu/state`, moved out of the Timeline's domain),
    `CpuControl` (`dockside.startCpuProfile` / `dockside.stopCpuProfile`, one toggle on `dockside.cpuRecording`).
- [x] **Map frames to the source**: script URLs filled from `Debugger.scriptParsed`, frames symbolicated through
      Metro (one column right when the first try fails), Hermes' empty arrow-function names replaced by the
      mapped name.
  - core: `CpuProfiler.analyze` unchanged.
  - test: `CpuProfileTest.kt` in `core`.
  - done: unchanged in core. One fix: Hermes gives the line that was running, not the function's, so a named
    function sampled at several lines was split into several bars and rows; it is now one frame at its first line
    sampled (anonymous functions keep their line). The plugin gets the fix too.
- [x] **Flame graph**: width is time in the function and its callees; click zooms into a bar, clicking one above
      zooms out; **Whole Profile** resets; tooltip shows self and total ms and "Double-click to open".
  - core: flattened `nodes` with totals.
  - protocol: `CpuProfileView.nodes`, `frames`.
  - extension: canvas renderer and hit-testing ported from `FlameGraph` (`at(x, y)`, `pathFrom`, `depth` capped at
    400 levels).
  - test: webview unit tests (layout of a three-level tree, zoom path); screenshot test in light and dark.
  - done: `src/perf/flame.ts` (tree from the flattened nodes, `layout`, `zoomOnClick`, `pathFrom`, `rowsOf`,
    `barAt`, texts) and the canvas in `webview/perf/PerformanceView.tsx`. The hovered bar is lightened with a
    white wash; the tooltip is the canvas' `title`.
- [x] **Colours by origin**: your code, React Native, React and scheduler, other libraries, engine, GC.
  - core: `kind` per frame.
  - extension: colour table from `cpuColor`.
  - test: core unit test of `kind` for sample paths (`/app/src/x.tsx`, `/…/node_modules/react-native/…`,
    `/…/node_modules/react/…`, `(garbage collector)`, `(program)`).
  - done: `CpuFrame.kind` in core, `CPU_COLORS` in `src/perf/flame.ts` (the Timeline's JS lane uses the same).
- [x] **Functions by self time**: top 300 without `(idle)`, "self ms (share) · total ms", name, where.
  - extension: virtualized list; double-click opens the source.
  - test: webview unit test on a recorded payload.
  - done: the daemon sends the top 300 without `(idle)`; the list renders them as plain rows (300 rows need no
    virtualizing).
- [x] **Double-click opens the source**: from a bar, a function, the Timeline's CPU spans.
  - extension: `openLocation` → `showTextDocument`.
  - test: `@vscode/test-electron` test that the editor opens the file at the line.
  - done: through the existing `dockside.openSource` command, for local paths only (as the Timeline).
- [x] **Save and open `.cpuprofile` files**: each profile saved (latest 20 kept); **Open CPU Profile…** loads one
      from Dockside or Chrome DevTools; **Show File** reveals the saved one.
  - core: `save` / `load` with the injected data directory.
  - protocol: `cpu.load`, `CpuProfileView.file`.
  - extension: open dialog; reveal via the `revealFileInOS` command.
  - test: core test that only 20 files are kept; load a Chrome DevTools fixture.
  - done: `cpu.load` (refuses a relative or missing path; a file that does not parse gives
    "x is not a CPU profile." and a later good load clears it), `dockside.openCpuProfile` (open dialog in the saved
    profiles' folder; a `Uri` argument skips it), `dockside.revealCpuProfile` (`revealFileInOS`).
- [x] **Busy stretches for the Timeline**: where the JS thread worked without a pause, with its main function.
  - core: `busyStretches` unchanged; read by `TimelineService`.
  - protocol: `CpuProfileView.busy`, and `CpuLaneData` in [timeline.md](timeline.md).
  - test: existing core tests.
  - done: `CpuProfileView.busy` with `top` / `ours` as frame indexes.
- [x] **MCP tool `rn_cpu_profile`** keeps working when VS Code hosts the daemon.
  - done: unchanged; its profile reaches the view through `cpu/profile`.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (`cdp`, `runtime` and the data directory
  first), [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [../foundations/webview-ui.md](../foundations/webview-ui.md)
  (canvas, theme classes, virtualized list), [../foundations/editor-integration.md](../foundations/editor-integration.md)
  (opening a location), [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (a running, connected app), [performance.md](performance.md) (the view
  that hosts the CPU tab), [timeline.md](timeline.md) (reuses the profile).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator:

1. Show the PerfLab preview (`src/app/dev-lab.tsx`; also the `/dev-lab` route). Press **Profile CPU**, scroll the
   SlowList for a few seconds, stop.
2. The status reads "N s profiled, JS thread busy X%". The flame graph has SlowList's render in the app colour
   under React's; the functions list has it near the top by self time.
3. Click its bar: the graph zooms to it; **Whole Profile** resets. Double-click it: `dev-lab.tsx` opens at the function.
4. **Show File** reveals a `.cpuprofile`; **Open CPU Profile…** on that file shows the same graph.
5. With the app stopped, **Profile CPU** shows "The app is not connected. Run it first."

## Settled during the work

- The CPU section is the **Performance** tab of the Dockside panel's webview (the Data group), not a view of its
  own: its toolbar has **Profile CPU** / **Stop CPU Profile**, **Open CPU Profile…**, **Whole Profile** and **Show
  File**. The rest of Performance ([performance.md](performance.md)) joins it later. The four commands are also in
  the Command Palette (start and stop switch on `dockside.cpuRecording`).
- The CPU methods and events moved from `TimelineDomain` to their own `CpuDomain` and `CpuProtocol.kt`.
- `cpu.profileFor`, `cpu.load` and `cpu.current` return `{ profile?: CpuProfileView, error?: string }` rather than
  `CpuProfileView | null`, so a failure says why. `cpu.profileFor` takes 1 ms to 5 minutes and is refused while a
  recording runs. `cpu/profile` is sent whenever a profile is made or opened, by any client.
- `CpuProfileView` has no `spans`: the Timeline reads them with its capture (`CpuLaneData`). Nodes are flattened
  depth first (a parent always comes before its children), cut at 400 levels as the plugin draws them.
- The CPU colours moved from the Timeline's `lanes.ts` to `src/perf/flame.ts`; `lanes.ts` re-exports them.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "profiles the JS thread, finds busy() in dev-lab.tsx and opens the
  saved profile again"): on `/dev-lab`, `cpu.profileFor` 4 s; busy() is one function at `dev-lab.tsx:22`, kind
  `ours`, then `dockside.openSource` opens `dev-lab.tsx` and `dockside.openCpuProfile` on the saved file gives the
  same tree. iOS (iPhone 17): 4.0 s, 835 nodes over 57 functions, busy() 353 ms total; 40 passed, 0 failed. Android
  (Medium_Phone_API_37.0): 4.8 s, 431 nodes over 41 functions, busy() 344 ms total; 40 passed, 0 failed.
- **Step 1–3 by hand** (iOS, dark theme): Profile CPU on PerfLab, stop after 5 s: "5.1 s profiled, JS thread busy
  9%." The graph runs from `(root)` through React's work loop (React colour) to `SlowList dev-lab.tsx:30` and
  `busy dev-lab.tsx:22` (app colour) over `[Native] dateNow` (engine colour); the list has busy() second by self time
  under `dateNow`. A click on SlowList zooms it to the full width with its callers faded; **Whole Profile** goes
  back; a double-click on busy opens `dev-lab.tsx` at line 22. Before this, the Android run found busy() split over
  several lines (the fix under "Map frames to the source").
- **Step 4**: the saved file is opened again by the integration check; the open dialog and **Show File**
  (`revealFileInOS`) were not tried by hand.
- **Step 5**: `DaemonTest` checks `cpu.start` and `cpu.profileFor` without the app: "The app is not connected. Run it first."
- Found by hand and fixed: the plain buttons had no disabled look, so **Whole Profile** and **Show File** looked
  clickable with nothing to act on.
- Unit tests: `CpuProfileTest` (9, with the merged lines, `kind`, the 20 kept files), `DaemonTest` (the flattened
  tree from a Chrome DevTools file, bad files), `test/unit/flame.test.ts` (8: tree, layout, zoom, hit-testing, texts).

## Gaps, risks, open questions

- VS Code's built-in JavaScript debugger ships a `.cpuprofile` viewer (a custom editor). Registering our own
  custom editor for `*.cpuprofile` would compete with it; the plan keeps **Open CPU Profile…** as a command with
  an open dialog. Whether to also offer a `CustomReadonlyEditorProvider` with `priority: "option"` is open
  (not verified against the current API).
- Payload size: a long profile can exceed several MB as JSON. Measure on a 30 s profile; if too large, the daemon
  prunes nodes under 0.1 ms or sends the tree lazily by subtree.
- `revealFileInOS` is not in the documented API reference (unverified, see [bug-report.md](bug-report.md)).
- Opening a location must not trigger the element inspector's cursor-follow (same guard as [timeline.md](timeline.md)).
- Not checked: the light theme's colours, a 30 s profile's payload size (4 s gave 835 nodes), the open dialog and
  **Show File** by hand.
