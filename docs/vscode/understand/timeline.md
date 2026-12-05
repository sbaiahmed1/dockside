# Timeline

**Phase:** P3 · **Status:** not started

## Goal

In VS Code, a Timeline view freezes the last 30 seconds of the app on one time axis: the instant replay of the
device screen on the left, the list of events and the selected event's details beside it, and lanes below
(Input, Route, App, Logs, Network, State, JS thread, Slow frames, Errors) with a cursor that scrubs the replay.
**Record with CPU Profile** profiles the JavaScript thread while the user reproduces a problem, and the
profile's calls are drawn under the lanes. Double-clicking an event opens its code, shows its request in
Network, or zooms to a busy stretch of the JS thread. This is the JetBrains Timeline tab, with the same data;
the drawing moves from Swing to a canvas in a webview. Exporting the capture as one HTML file is
[bug-report.md](bug-report.md).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/timeline/TimelineService.kt` (`Lane`, `TimelineEvent`,
  `TimelineCapture`, `TimelineService.record`, `onTouch`, `onKey`, `note`, `events(from, to)`, `capture(seconds)`,
  `describe(events, end, details)`; the `capture` StateFlow; constants `MAX_RECORDED = 2000`,
  `LONG_FRAME_MS = 100`, `STATE_TIMEOUT_MS = 5000`).
- Sources it reads: `LogService` (logs and errors), `NetworkService.all()`, `PerformanceService.slow` and
  `.points` (slow commits, long JS frames), `CrashService.crashes`, `CpuProfiler.profile` (busy stretches),
  `StateService.list()` (state history), `RouterService.current`, `RuntimeBridge.state`, `AppRunner.state`,
  `RecordingService.replayFrames()` (see [recording.md](recording.md)), `DeviceManager.selected`.
- Callers that feed it: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (touches, keys and hardware
  buttons call `onTouch`, `onKey`, `note(Lane.INPUT, …)`), `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`
  (agent touches and keys with source `"agent"`), `plugin/src/main/kotlin/dev/dockside/apptools/AppToolsService.kt`
  (`note(Lane.APP, "Command: …")`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/TimelinePanel.kt`: toolbar `DocksideTimeline` with **Capture**,
  **Record with CPU Profile** / **Stop and Capture** (toggles on `CpuProfiler.recording`), **Zoom In**, **Zoom Out**,
  **Whole Capture**, **Export Bug Report…**; `FrameView` (replay frame at the cursor), an event list (time from the
  end, lane, title; warnings red, future events grey), a details text area, `LanesView` (drag to scrub, ⌘/Ctrl +
  wheel zooms, Shift + wheel pans, tooltips, the CPU spans under the lanes), `openEvent` (JS lane → `zoomTo`,
  location → `InspectorService.open`, request → `DeviceWindow.showTab("Network")`), `openFrame` (a CPU span → source).
  Registered as the "Timeline" tab in `plugin/src/main/kotlin/dev/dockside/ui/DocksideToolWindowFactory.kt`.
- Colours of CPU spans: `cpuColor` in `plugin/src/main/kotlin/dev/dockside/ui/FlameGraph.kt`.
- MCP: `rn_timeline` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt` (uses `events` and `describe`).
- Tests: `plugin/src/test/kotlin/dev/dockside/timeline/TimelineTest.kt` (`describe` output, bug report contents).

## Core work

- Move `timeline/TimelineService.kt` into `core`. Replace `@Service(Service.Level.PROJECT)` + `Project` with
  `DocksideContext` and constructor injection of the services it reads (see `foundations/core-extraction.md`).
  It has no Swing or PSI code; the only IntelliJ imports are the service annotations.
- It has to move after `logs`, `network`, `perf`, `crash`, `router`, `state`, `recording`, `runtime` and
  `project/AppRunner` (its state flows), since it subscribes to all of them.
- **Input recording moves out of the UI.** Today `DevicePanel.kt` calls `onTouch` / `onKey` / `note`. In the
  daemon the `device.touch`, `device.key` and `device.button` handlers (see [../run-debug/device.md](../run-debug/device.md))
  call them, so touches from the VS Code webview, from the JetBrains panel and from MCP all land in the Input lane.
  The JetBrains `DevicePanel` then stops calling the timeline itself.
- `TimelineCapture.frames` holds up to 300 JPEGs (≤ 32 MB, see [recording.md](recording.md)). They are not sent in
  the JSON result: the daemon keeps the last capture (as the `capture` StateFlow does today) under a `captureId`
  and serves its frames on the frame channel (`foundations/daemon-protocol.md`).
- Event locations (`StackFrame`) are sent as `SourceLocation = { file: string, line: number, column: number }`
  (absolute path, 1-based line). Events are already resolved in core (logs and crashes are symbolicated by their
  services, CPU frames by `CpuProfiler`), so the extension only opens them.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `timeline.capture` | request | `{ seconds?: number }` (default 30) → `TimelineCaptureInfo` |
| `timeline.current` | request | `{}` → `TimelineCaptureInfo \| null` (the last capture, for a view opened later) |
| `timeline.frame` | request | `{ captureId: string, index: number }` → `{ url: string }` (frame-channel URL of the JPEG), or the frames are pushed on the frame channel, see open questions |
| `timeline.events` | request | `{ from: number, to?: number, details?: boolean }` → `{ events: TimelineEvent[], text: string }` (what `rn_timeline` returns) |
| `timeline/captured` | event | `TimelineCaptureInfo` (a capture made by another client, e.g. the MCP tool or Record with CPU Profile) |

`TimelineCaptureInfo` = `{ captureId: string, capturedAt: number, start: number, end: number, app: string,
device: string, frames: { index: number, t: number }[], events: TimelineEvent[], cpu?: CpuLaneData }`.

`TimelineEvent` = `{ time: number, lane: "input" | "route" | "app" | "log" | "network" | "state" | "js" |
"performance" | "error", laneLabel: string, title: string, detail?: string, end?: number, warning: boolean,
location?: SourceLocation, requestId?: string }`.

`CpuLaneData` = `{ wallStart: number, frames: CpuFrameInfo[], spans: { depth: number, startMs: number, endMs: number,
frame: number }[] }`, the same frame table as [cpu-profiler.md](cpu-profiler.md).

## VS Code surface

- A **Timeline** webview view in the `dockside` views container (the bottom panel suits its width; placement is
  decided in `foundations/webview-ui.md`). Layout as in JetBrains: replay frame | event list over details, the
  lanes below in a resizable split (the lanes get more room when a CPU profile is shown, 0.45 instead of 0.72).
- The lanes are drawn on a `<canvas>`: one row per lane that has events, request bars from `time` to `end`,
  warning marks, the cursor, and the CPU spans (`depth` rows, coloured by origin) under them. Hit-testing for
  tooltips and double-clicks runs in the webview.
- Commands: `dockside.captureTimeline` (**Capture**), `dockside.recordTimelineWithCpuProfile` (toggles to
  **Stop and Capture** through a `dockside.cpuRecording` context key), `dockside.timelineZoomIn`,
  `dockside.timelineZoomOut`, `dockside.timelineWholeCapture`, `dockside.exportBugReport` (see
  [bug-report.md](bug-report.md)). The view title bar shows them as `view/title` menu items.
- Webview → extension messages: `openLocation { file, line, column }` →
  `vscode.window.showTextDocument(vscode.Uri.file(file), { selection: new vscode.Range(line - 1, column, line - 1, column) })`;
  `showRequest { requestId }` → reveals the Network view and selects the request (see
  [../run-debug/network.md](../run-debug/network.md)).
- Status line inside the view: "30 s captured, N events (M warnings), K frames. Drag along the lanes to scrub;
  double-click an event to open its code or request."
- No settings.

## Sub-features

- [ ] **Record input, routes and the app's lifecycle as they happen**: taps, long presses, swipes, pinches, typed
      text, keys and hardware buttons (with "agent" as source when an agent did it), route changes, "JavaScript
      started / stopped", run steps, "Launched …", "Run failed", app commands; 2000 events kept.
  - core: `TimelineService` in `core`; the device input handlers in the daemon call `onTouch` / `onKey` / `note`
    (moved out of `DevicePanel.kt`).
  - protocol: none of its own (fed by `device.touch`, `device.key`, `device.button`, `appTools.run`).
  - extension: nothing; the device webview already sends touches through `device.touch`.
  - test: `TimelineTest.kt` in `core`; a new core test that a DOWN/UP pair through the daemon's touch handler
    gives one "Tap (x, y)" event, and a moved one a "Swipe".
- [ ] **Gather the other services' events for a time range**: logs (errors to the Errors lane), requests with
      duration and outcome, slow commits and JS frames over 100 ms, crashes with the first project frame, the last
      CPU profile's busy stretches (with the function in the app's code), state actions (asked from the app, 5 s
      timeout, "(found)" skipped).
  - core: `TimelineService.events(from, to)` unchanged.
  - protocol: `timeline.events`.
  - extension: none directly (used by `timeline.capture` and the MCP tool).
  - test: core test with fake services giving one event of each lane, sorted by time.
- [ ] **Capture**: freeze the replay frames and every event of the same time (the last 30 s when there is no
      replay); the view captures once when first shown, as today.
  - core: `TimelineService.capture()`; keep the last capture with an id.
  - protocol: `timeline.capture`, `timeline.current`, `timeline/captured`.
  - extension: `dockside.captureTimeline`; the view shows "Capturing…" then the status line, or "Could not
    capture: …".
  - test: protocol contract test that the result has no frame bytes and the frame list matches the replay.
- [ ] **Replay frame at the cursor**: the frame shown is the last one at or before the cursor time.
  - core: frames kept with the capture; served by index.
  - protocol: `timeline.frame` or the frame channel (open question).
  - extension: an `<img>` (or canvas) scaled to fit; frames fetched on demand and cached by index in the webview.
  - test: webview unit test that seeking to t picks the frame `indexOfLast { it.t <= t }`.
- [ ] **Event list and details**: time from the end ("−12.3s"), lane, title; warnings in the error colour,
      events after the cursor greyed; selecting one moves the cursor and shows title, `file:line` and detail.
  - extension: virtualized list from the webview kit; colours from VS Code theme variables
    (`--vscode-errorForeground`, `--vscode-descriptionForeground`).
  - test: webview unit test on a recorded `TimelineCaptureInfo`.
- [ ] **Lanes with scrubbing and zoom**: only lanes that have events; drag to scrub; **Zoom In** / **Zoom Out** /
      **Whole Capture**; ⌘ or Ctrl + wheel zooms around the cursor, Shift + wheel pans; tooltips on events.
  - extension: canvas renderer ported from `LanesView` (`timeAt`, `zoom`, `zoomTo`, `pan`, `setView`), redrawn on
    resize with `devicePixelRatio`.
  - test: webview unit tests for the time ↔ x mapping and zoom limits; screenshot test of a recorded capture.
- [ ] **Record with CPU Profile**: start the CPU profiler, reproduce, **Stop and Capture**: the capture carries the
      profile's spans and the JS lane's busy stretches.
  - core: `CpuProfiler.start()` / `stop()` then `TimelineService.capture()` (the capture keeps the profile when it
    overlaps the captured time).
  - protocol: `cpu.start`, `cpu.stop`, `cpu/state` from [cpu-profiler.md](cpu-profiler.md), then `timeline.capture`.
  - extension: the toggle command; status "Profiling… reproduce the problem, then press Stop." and the profiler's
    error text ("Profiling needs Hermes.") when it fails.
  - test: by hand on both platforms (Hermes only).
- [ ] **JS thread calls under the lanes**: the profile's call spans by depth, coloured by origin (your code,
      React Native, React, other libraries, engine, garbage collector); double-click a span opens its source.
  - core: `CpuProfile.spans` sent as `CpuLaneData`.
  - extension: canvas rows under the lanes; `openLocation` only for frames whose file starts with `/`.
  - test: webview unit test that spans narrower than a pixel are skipped and labels clip.
- [ ] **Open an event**: a JS busy stretch zooms the lanes to it; an event with a location opens the code; a
      request shows it in Network.
  - extension: `openLocation` and `showRequest` messages.
  - test: `@vscode/test-electron` test that `openLocation` opens the file at the line.
- [ ] **MCP tool `rn_timeline`** keeps working when the daemon runs under VS Code (it calls core directly).

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md), [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md)
  (frame channel), [../foundations/webview-ui.md](../foundations/webview-ui.md) (canvas, virtualized list, theme
  colours), [../foundations/extension-shell.md](../foundations/extension-shell.md), [../foundations/editor-integration.md](../foundations/editor-integration.md)
  (opening a location), [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/device.md](../run-debug/device.md) (input handlers), [../run-debug/logs.md](../run-debug/logs.md),
  [../run-debug/network.md](../run-debug/network.md), [../run-debug/crashes.md](../run-debug/crashes.md),
  [../run-debug/router.md](../run-debug/router.md), [recording.md](recording.md) (instant replay),
  [cpu-profiler.md](cpu-profiler.md), [performance.md](performance.md), [state.md](state.md).

## Acceptance

On `examples/expo-app`, run from VS Code on the iOS simulator, then on the Android emulator:

1. Tap through the shop, open a product (a request), add it to the cart (a Redux action), let a log print.
2. Open the Timeline view: it captures at once. The replay shows the last seconds; the lanes show Input (taps),
   Route (`/shop/…`), Network (the product request with its duration), State (the cart action), Logs.
3. Drag along the lanes: the replay frame follows and later events grey out. ⌘ + wheel zooms, Shift + wheel pans,
   Whole Capture resets.
4. Double-click a log with a location: the file opens at the line. Double-click the request: the Network view shows it.
5. Show the PerfLab preview (`src/app/dev-lab.tsx`, also the `/dev-lab` route), press **Record with CPU Profile**,
   scroll the 120 ms SlowList, **Stop and Capture**: the JS thread lane shows busy stretches naming SlowList and the
   calls appear under the lanes; double-clicking a span in `dev-lab.tsx` opens it.
6. Run `rn_timeline` from an agent: the same events as text.

## Gaps, risks, open questions

- **Frame transport (open):** fetching JPEGs by URL from the daemon's local server needs the webview CSP to allow
  `http://127.0.0.1:<port>` and, in remote setups, `WebviewOptions.portMapping`. Sending them through
  `postMessage` as base64 (≤ 32 MB) also works but is heavier. To decide with `foundations/daemon-protocol.md`;
  not verified against the current VS Code API.
- Opening a location moves the editor cursor, which the element inspector's "follow the cursor" would take as a
  new selection (JetBrains calls `ElementLocator.ignoreNextNavigation()`). The extension needs the same guard
  (see [../inspect/element-inspector.md](../inspect/element-inspector.md)).
- State events need a call into the app (up to 5 s); `timeline.capture` must not block the daemon's other requests.
- VS Code has its own "Timeline" view in the Explorer (file history). The Dockside view needs a distinct title
  ("Dockside Timeline") or lives only inside the `dockside` container to avoid confusion.
