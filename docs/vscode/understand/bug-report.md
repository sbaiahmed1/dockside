# Bug report

**Phase:** P3 · **Status:** not started

## Goal

From the Timeline view, **Export Bug Report…** saves the current capture as one HTML file that opens in any
browser with nothing loaded from the network: the replay with a scrubber, the events in step with it (those up to
the shown frame highlighted), filters by lane, and each event's details, including the request headers and bodies
of network events (authorization, cookies and set-cookie hidden). It is what the JetBrains Timeline tab exports
today. The HTML generator is already free of IntelliJ, so the VS Code work is a save dialog, a protocol call and a
reveal.

## JetBrains reference

- Kotlin (pure: imports only `kotlinx.serialization` and `java.*`): `plugin/src/main/kotlin/dev/dockside/timeline/BugReport.kt`
  (`BugReport.write(capture, file, note, requests)`, `html(...)`, `defaultName(capture)`, `FPS = 5` frames a
  second kept, the inline `TEMPLATE` with light and dark colours, `</` escaped so no text can close its script).
- Kotlin (UI, to move): `TimelinePanel.requestDetail(request, network)` in
  `plugin/src/main/kotlin/dev/dockside/ui/TimelinePanel.kt` (request and response headers and bodies, secrets
  hidden, bodies cut at 4000 / 8000 characters); `TimelinePanel.export()` (`FileSaverDescriptor` "Export Bug
  Report", `.html`, starting in the project folder; `RevealFileAction.openFile` on success; status "Saved …" or
  "Could not save: …").
- Types it reads: `TimelineCapture`, `TimelineEvent`, `Lane` in `plugin/src/main/kotlin/dev/dockside/timeline/TimelineService.kt`;
  `RecordingService.ReplayFrame` in `plugin/src/main/kotlin/dev/dockside/recording/RecordingService.kt`;
  `NetworkService.all()` and `NetworkRequest` in `plugin/src/main/kotlin/dev/dockside/network/`.
- Tests: `plugin/src/test/kotlin/dev/dockside/timeline/TimelineTest.kt` ("the report holds the frames and events,
  and no text can close its script").

## Core work

- Move `timeline/BugReport.kt` into `core` as it is, together with `TimelineService.kt`
  (see [timeline.md](timeline.md)).
- Move `requestDetail` out of `TimelinePanel`'s companion into `core` (next to `BugReport`, or into
  `network/` as `NetworkRequest.reportText()`), so the JetBrains panel and the daemon share it.
- Add a core entry point `BugReport.export(captureId, file, note)` that looks up the kept capture and the
  network requests by id, then calls `write`. Writing runs on the IO dispatcher, as today.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `timeline.exportBugReport` | request | `{ captureId: string, path: string, note?: string }` → `{ path: string }`; error with the message on failure |
| `timeline.bugReportName` | request | `{ captureId: string }` → `{ name: string }` (`BugReport.defaultName`, e.g. "Bug report Shop 2026-12-05 10.42.07.html") |

## VS Code surface

- Command `dockside.exportBugReport` (**Export Bug Report…**), in the Timeline view's title bar; enabled only
  when a capture exists (context key `dockside.timelineHasCapture`).
- `vscode.window.showSaveDialog({ defaultUri: <workspace folder>/<defaultName>, filters: { HTML: ["html"] },
  title: "Export Bug Report" })` in place of `FileSaverDescriptor`.
- On success: an information message "Saved <name>" with **Reveal** (runs the `revealFileInOS` command, see open
  questions) and **Open in Browser** (`vscode.env.openExternal(vscode.Uri.file(path))`). On failure: a warning
  "Could not save: …".
- No settings.

## Sub-features

- [ ] **One self-contained HTML file**: replay frames as `data:image/jpeg;base64` at most 5 a second, events with
      times relative to the start, lanes, app, device, capture time, duration; light and dark colours; no network
      access.
  - core: `BugReport.html` unchanged in `core`.
  - protocol: `timeline.exportBugReport`.
  - extension: none beyond the command.
  - test: `TimelineTest.kt` runs against `core`; a protocol test writes to a temp file and checks the embedded data.
- [ ] **Request details in network events**: headers, bodies (cut), secrets hidden.
  - core: `requestDetail` moved to `core`; passed as the `requests` lookup.
  - test: new core test that `Authorization`, `Cookie` and `Set-Cookie` values read "(hidden)".
- [ ] **Save dialog with a default name**: starts in the workspace folder with `BugReport.defaultName`.
  - protocol: `timeline.bugReportName`.
  - extension: `showSaveDialog` as above.
  - test: `@vscode/test-electron` test with the dialog stubbed: the file exists and starts with `<!doctype html>`.
- [ ] **Reveal after saving**: as `RevealFileAction.openFile`.
  - extension: notification with **Reveal** and **Open in Browser**.
  - test: by hand.

## Depends on

- [timeline.md](timeline.md) (the capture and its id), [recording.md](recording.md) (replay frames),
  [../run-debug/network.md](../run-debug/network.md) (requests).
- [../foundations/core-extraction.md](../foundations/core-extraction.md), [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/extension-shell.md](../foundations/extension-shell.md), [../foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator:

1. Use the shop for a few seconds (open a product, add it to the cart), open the Timeline view.
2. **Export Bug Report…**: the save dialog proposes "Bug report <app> <date>.html" in the project folder; save.
3. **Open in Browser**: the replay plays with its scrubber, the events highlight in step, lane filters work, the
   product request shows its headers and body, and an `Authorization` header (if any) reads "(hidden)".
4. Turn the network off and reload the page: it still works (nothing fetched).

## Gaps, risks, open questions

- `revealFileInOS` is a built-in VS Code command, but it is not in the documented extension API reference;
  check it still takes a `Uri` argument (not verified). Fallback: `vscode.env.openExternal` on the folder.
- File size: 30 s at 5 frames a second is up to 150 JPEGs at ≤ 1280 px, a few MB. Same as JetBrains.
- `docs/plugin-roadmap-2.md` item 20 ("Shareable bug reports" with the replay video and device information) is
  still open in JetBrains; the VS Code port copies today's export and picks up item 20 when it lands in `core`.
