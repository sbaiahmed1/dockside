# Recording

**Phase:** P3 · **Status:** not started

## Goal

In VS Code, the device view's toolbar has **Screenshot** (a PNG at the device's resolution, saved and copied to the
clipboard), **Record Screen** / **Stop Recording** (an H.264 MP4 of the device screen) and **Save Replay** (the
last 30 seconds as an MP4, from an instant replay that is always kept). Each saved file is announced with a
notification that reveals it. The instant replay's frames are also what the Timeline and the bug report show
([timeline.md](timeline.md), [bug-report.md](bug-report.md)). Same as the JetBrains device toolbar; the video is
encoded by the bundled macOS helper (`dockside-sim-helper --encode`) for both iOS and Android devices.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/recording/RecordingService.kt` (`ReplayFrame`, `replayFrames()`,
  `clearReplay()`, `JpegEncoder` (upright, scaled, one draw into a reused image), `screenshot()` (`captureFull()` or
  the latest frame, PNG), `currentImage()`, `saveReplay()`, `startRecording()`, `stopRecording()`,
  `startEncoder(file)` (`SimHelper.locate()`, `--encode <file>`), `writeFrame` (`[length:u32][timestampMicros:u64][jpeg]`),
  `outputFile` (`~/Pictures/Dockside`, `~/Movies/Dockside`, "Screenshot|Recording|Replay <device> <date>.png|mp4");
  constants: replay 10 frames a second, 30 s, ≤ 32 MB, ≤ 1280 px long side, quality 0.7; recording 15 frames a
  second at full size, quality 0.8; the replay is dropped when the device changes or the project closes).
- Helper: `sim-helper/Sources/HelperCore/VideoWriter.swift` (AVAssetWriter, H.264, frames scaled to the first
  frame's size, even dimensions), entry `--encode` in `sim-helper/Sources/dockside-sim-helper/main.swift`.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/RecordingActions.kt`: **Screenshot** ("Save a screenshot and copy it to
  the clipboard"; image straight to the system clipboard), **Record Screen** toggle (**Stop Recording** while on;
  "Could not record" warning), **Save Replay** ("Save the last 30 seconds of the device screen as a video"); all
  enabled only when frames arrive; `report()` notifications ("Screenshot saved and copied", "Recording saved",
  "Replay saved (last 30 seconds)") with **Reveal**.
- MCP: `rn_screenshot`, `rn_record` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/recording/ReplayEncoderTest.kt`, `sim-helper/Tests/HelperCoreTests/VideoWriterTests.swift`.

## Core work

- Move `recording/RecordingService.kt` into `core`: replace `@Service` + `Project` + `Disposable` with
  `DocksideContext` and its lifecycle. It uses `java.awt.image` and `javax.imageio` only, which work in a headless
  JVM (the daemon runs with `java.awt.headless=true`, see `foundations/daemon-packaging.md`).
- Frames: today the service decodes every frame (`Frame.image` as `BufferedImage`). In the daemon, iOS frames reach
  the webview as JPEG without re-encoding (`foundations/daemon-protocol.md`); the replay still needs them decoded and
  re-encoded at ≤ 1280 px, 10 a second. Keep that path, but skip the decode when an incoming JPEG is already upright
  and small enough (to measure, see open questions).
- `SimHelper.locate()` takes the injected helper path (see `foundations/core-extraction.md`); the daemon package ships
  the helper on macOS.
- Output folders stay `~/Pictures/Dockside` and `~/Movies/Dockside`.
- The image-to-clipboard step leaves core: JetBrains keeps `Toolkit.systemClipboard`; VS Code needs another route
  (open question).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `recording.screenshot` | request | `{ copy?: boolean }` → `{ path: string, width: number, height: number }` |
| `recording.start` | request | `{}` → `{}`; error "Video encoding needs the bundled helper (macOS)." |
| `recording.stop` | request | `{}` → `{ path: string }` |
| `recording.saveReplay` | request | `{}` → `{ path: string }` |
| `recording/state` | event | `{ recording: boolean }` (also when an agent starts or stops one through `rn_record`) |

## VS Code surface

- Three buttons on the device webview's toolbar (see [../run-debug/device.md](../run-debug/device.md)), enabled when
  the device view has frames; the record button shows a red stop icon while recording.
- Commands: `dockside.screenshot`, `dockside.toggleScreenRecording` (title **Record Screen** / **Stop Recording**
  through a `dockside.recording` context key), `dockside.saveReplay`. Optional keybindings, none by default.
- A status bar item "● REC" while recording, which stops it on click.
- Notifications: `vscode.window.showInformationMessage("Recording saved", "Reveal", "Open")` → the `revealFileInOS`
  command or `vscode.env.openExternal(vscode.Uri.file(path))`; failures as `showWarningMessage("Could not save", …)`.
- No settings (same as JetBrains).

## Sub-features

- [ ] **Screenshot**: at the device's resolution when it can be captured, else the latest streamed frame, upright;
      saved as PNG and copied to the clipboard.
  - core: `screenshot()`.
  - protocol: `recording.screenshot`.
  - extension: command and toolbar button; notification "Screenshot saved and copied" with **Reveal**; the copy to
    the clipboard per the open question below.
  - test: core test with a fake session (rotation applied); `@vscode/test-electron` test that the file exists.
- [ ] **Record Screen**: full-size frames at 15 a second, even with the device view hidden, piped to the helper;
      **Stop Recording** finishes the MP4.
  - core: `startRecording`, `stopRecording`, the stream demand that keeps frames coming while hidden.
  - protocol: `recording.start`, `recording.stop`, `recording/state`.
  - extension: toggle, context key, status bar item.
  - test: `VideoWriterTests.swift`; core test that the frame protocol written to a fake process matches
    `[length][timestamp][jpeg]`.
- [ ] **Instant replay**: always keep the last 30 s at 10 frames a second, ≤ 1280 px, ≤ 32 MB; drop it when the
      device changes.
  - core: replay buffer and `JpegEncoder` unchanged.
  - test: `ReplayEncoderTest.kt` in `core`.
- [ ] **Save Replay**: the buffer encoded to MP4.
  - core: `saveReplay`.
  - protocol: `recording.saveReplay`.
  - extension: command and button; notification "Replay saved (last 30 seconds)".
  - test: by hand on both platforms.
- [ ] **Replay frames for the Timeline**: `replayFrames()` read by `TimelineService.capture`.
  - core: unchanged; see [timeline.md](timeline.md).
- [ ] **MCP tools `rn_screenshot` and `rn_record`** keep working, and the VS Code toolbar follows a recording an
      agent started (`recording/state`).

## Depends on

- [../run-debug/device.md](../run-debug/device.md) (frames, toolbar, stream demand),
  [../foundations/core-extraction.md](../foundations/core-extraction.md) (helper path), [../foundations/daemon-packaging.md](../foundations/daemon-packaging.md)
  (headless AWT, the bundled helper), [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/extension-shell.md](../foundations/extension-shell.md) (status bar, notifications),
  [../foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator:

1. **Screenshot**: a PNG appears in `~/Pictures/Dockside` named after the device, upright also in landscape; the
   notification's **Reveal** shows it in Finder; pasting into an image-aware app pastes it (see open question).
2. **Record Screen**, scroll the shop for 10 s, **Stop Recording**: an MP4 in `~/Movies/Dockside` plays the scroll
   at about 15 frames a second. Hide the device view while recording: the video keeps going.
3. Use the app for 40 s, **Save Replay**: an MP4 of the last ~30 s.
4. Switch devices, **Save Replay** at once: only frames from the new device.
5. An agent calls `rn_record` start: the toolbar shows **Stop Recording** and the "● REC" item.

## Gaps, risks, open questions

- **Image to the clipboard (open):** `vscode.env.clipboard` reads and writes text only (checked in the API
  reference). Options: the webview writes the PNG with `navigator.clipboard.write([new ClipboardItem({"image/png": blob})])`
  (needs focus and permission inside a webview, not verified), or the daemon copies it with a macOS command
  (`osascript` with the file as «class PNGf»). Until decided, the notification reads "Screenshot saved".
- Video needs macOS (AVFoundation in the helper), also for Android devices: same as JetBrains. A Windows / Linux
  port would need another encoder (out of scope).
- Decoding every iOS frame in the daemon only for the replay costs CPU that JetBrains pays anyway for display; to
  measure on a 120 Hz simulator before choosing to keep it, sample it, or skip the decode.
- `revealFileInOS` is not in the documented API reference (unverified, see [bug-report.md](bug-report.md)).
