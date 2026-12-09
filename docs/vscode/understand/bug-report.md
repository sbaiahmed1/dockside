# Bug report

**Phase:** P3 · **Status:** done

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

- [x] **One self-contained HTML file**: replay frames as `data:image/jpeg;base64` at most 5 a second, events with
      times relative to the start, lanes, app, device, capture time, duration; light and dark colours; no network
      access.
  - core: `BugReport.html` unchanged in `core`.
  - protocol: `timeline.exportBugReport`.
  - extension: none beyond the command.
  - test: `TimelineTest.kt` runs against `core`; a protocol test writes to a temp file and checks the embedded data.
  - done: `BugReport.html` unchanged; `timeline.exportBugReport` writes on the IO dispatcher and returns the path.
    `DaemonTest` "a capture is exported as one HTML file with its default name, and bad targets are refused" writes
    into a folder that does not exist yet and checks the doctype and the note.
- [x] **Request details in network events**: headers, bodies (cut), secrets hidden.
  - core: `requestDetail` moved to `core`; passed as the `requests` lookup.
  - test: new core test that `Authorization`, `Cookie` and `Set-Cookie` values read "(hidden)".
  - done: `requestDetail` was already in `core`; the new `BugReport.export(capture, file, network, note)` looks the
    requests up by id, and the JetBrains panel calls it too (its unused copy in `TimelinePanel` is gone).
    `TimelineTest` "request details hide credentials and cut long bodies".
- [x] **Save dialog with a default name**: starts in the workspace folder with `BugReport.defaultName`.
  - protocol: `timeline.bugReportName`.
  - extension: `showSaveDialog` as above.
  - test: `@vscode/test-electron` test with the dialog stubbed: the file exists and starts with `<!doctype html>`.
  - done: `TimelineControl.exportBugReport()`. The command takes an optional `Uri` that skips the dialog, which is
    how the integration check "exports the capture as one self-contained HTML bug report" runs it.
- [x] **Reveal after saving**: as `RevealFileAction.openFile`.
  - extension: notification with **Reveal** and **Open in Browser**.
  - test: by hand.
  - done: "Saved <name>" with **Reveal** (`revealFileInOS` with the file's `Uri`) and **Open in Browser**.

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

## Settled during the work

- The button is **Export Bug Report…** in the Timeline tab's toolbar, next to Capture: the Timeline is a tab of the
  Dockside panel's webview, not a view of its own, so it has no title bar. The command is also in the Command
  Palette while `dockside.timelineHasCapture` is set (on `timeline/captured`, cleared when the daemon stops).
- The export takes the last capture (`timeline.current`), as the JetBrains tab does. A capture id replaced by a
  newer capture is refused with "That capture was replaced by a newer one."; a relative path with "The path is not
  absolute.".
- While adding the daemon test, a race came out in `TimelineDomain`: `drop(1)` on the capture StateFlow skipped a
  capture made before the collector subscribed, so `timeline/captured` was never sent and the test hung. The
  collectors now skip only the initial `null` (`filterNotNull()`).

## Acceptance results

Integration check on `examples/expo-app` (it captures, asks for the default name, exports through the command
with the dialog skipped, then checks the doctype, that nothing is loaded over `http(s)`, that frames are embedded
and that no bearer token is in the file):

- iOS simulator (iPhone 17): "Bug report expo-app ….html", 2376 KB, 53 frames, 41 events; 39 passed, 0 failed. (A first run
  had the router check time out going back from `/shop/cart`, which this work does not touch; it passed on the rerun.)
- By hand in VS Code 1.149 on the iPhone 17 (with `files.simpleDialog.enable`, so the dialog could be driven): the
  Timeline tab captured on opening (30 s, 6 events, 173 frames); **Export Bug Report…** opened "Export Bug Report"
  in the project folder with "Bug report expo-app 2026-12-09 21.28.28.html"; OK saved a 3.9 MB file and showed
  "Saved …" with **Reveal** and **Open in Browser**. Reveal raised no error, but what Finder showed was not
  checked from here; the page was not opened in a browser in this run.
- Android emulator (Medium Phone API 37): "Bug report expo-app ….html", 2246 KB, 55 frames, 36 events; 39 passed,
  0 failed.

## Gaps, risks, open questions

- `revealFileInOS` is a built-in VS Code command that is not in the documented extension API reference (Context7
  has no VS Code API docs to check it against); it is called with the file's `Uri`. **Open in Browser** does not
  depend on it.
- The native save dialog and the notification buttons are not driven by the tests (argent cannot reach native
  macOS dialogs from the Electron target); the integration check passes the target `Uri` instead.
- File size: 30 s at 5 frames a second is up to 150 JPEGs at ≤ 1280 px, a few MB. Same as JetBrains.
- `docs/plugin-roadmap-2.md` item 20 ("Shareable bug reports" with the replay video and device information) is
  still open in JetBrains; the VS Code port copies today's export and picks up item 20 when it lands in `core`.
