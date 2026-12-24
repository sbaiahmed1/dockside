# Device

**Phase:** P1 · **Status:** done

## Goal

A Dockside view in VS Code shows the selected iOS simulator, Android emulator or Android phone live, and the
developer uses it with the mouse and keyboard as in the JetBrains device panel: pick a device, boot or shut it
down, tap, swipe, pinch, type, press hardware buttons, rotate. A cabled iPhone is shown view-only. A second device
can be shown next to the first. Frames are decoded at full rate only while the view is visible, like
`StreamDemand` today. Everything below the Swing panel (`device/**`) is reused from `core`; only the screen widget
and toolbar are new (a webview).

## JetBrains reference

- Kotlin, device model and manager: `plugin/src/main/kotlin/dev/dockside/device/Device.kt` (`DeviceDescriptor`,
  `TouchEvent`, `HardwareButton`, `Orientation`, `SpecialKey`, `SessionCapabilities`, `DeviceSession`,
  `DeviceProvider`), `device/DeviceManager.kt` (list, select, boot, shut down, input queue, mirror, viewport),
  `device/BaseDeviceSession.kt`, `device/StreamDemand.kt`, `device/Geometry.kt` (`displayedToNative`),
  `device/HidKeys.kt`, `device/JpegFrames.kt`.
- iOS: `device/ios/IosDeviceProvider.kt`, `device/ios/Simctl.kt`, `device/ios/SimHelper.kt` (locates the binary),
  `device/ios/SimHelperSession.kt` (simulator, and view-only capture of a cabled iPhone with `--capture-device`),
  `device/ios/SimctlScreenshotSession.kt` (fallback), `device/ios/Devicectl.kt` (physical iPhones).
- Android: `device/android/AndroidDeviceProvider.kt`, `device/android/AndroidSdk.kt`, `device/android/RunningEmulators.kt`
  (gRPC port and token from the emulator's discovery files), `device/android/EmulatorGrpcSession.kt`
  (`streamScreenshot` RGB888, `sendTouch`, `sendKey`, `setPhysicalModel` for rotation), `device/android/Adb.kt`,
  `device/android/AdbShell.kt`, `device/android/AdbSession.kt` (phones: input through `adb shell input`),
  `device/android/PhoneScreens.kt` (`screenrecord --output-format=h264` piped into `dockside-sim-helper --decode-h264`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (device combo, two toolbar rows; actions *Refresh
  Devices*, *Shut Down Device* / *Start Device*, *Home*, *Back*, *Recent apps*, *Lock*, *Volume up*, *Volume down*,
  *Rotate*, *Mirror to Another Device*), `ui/DeviceScreen.kt` (paints frames, mouse → touch, Alt-drag → two-finger
  pinch mirrored around the centre, key mapping to `SpecialKey`, typed characters), `ui/DocksideToolWindowFactory.kt`
  (calls `StreamDemand.setShown` on tool window visibility).
- Helper: `sim-helper/Sources/HelperCore/Protocol.swift` (stdout `[type:u8][len:u32][payload]`, frame = width,
  height, JPEG; event = JSON. stdin commands `touch`, `keypress`, `type`, `key`, `button`, `orientation`, `maxSize`,
  `quality`), `sim-helper/Sources/HelperCore/Helper.swift`, `sim-helper/Sources/HelperCore/DTUHID.swift`,
  `sim-helper/Sources/HelperCore/FrameStream.swift`, `sim-helper/Sources/HelperCore/FrameEncoder.swift`,
  `sim-helper/Sources/HelperCore/H264Screen.swift`, `sim-helper/Sources/HelperCore/KeyboardLayout.swift`,
  `sim-helper/Sources/HelperCore/DeviceScreen.swift`, `sim-helper/Sources/dockside-sim-helper/main.swift`.
- Tests today: `plugin/src/test/kotlin/dev/dockside/device/` (`DeviceParsingTest`, `StreamDemandTest`, `ViewportTest`,
  `JpegFramesTest`, `FullCaptureTest`, `DeviceIntegrationTest`), `device/android/PhoneScreenTest.kt`,
  `device/ios/DevicectlTest.kt`.

## Core work

`device/**` moves to `core` as it is, with these replacements:

- `@Service(PROJECT)` `DeviceManager` becomes a plain class owned by the daemon's per-workspace `DocksideContext`;
  `thisLogger()` becomes the core logger; the last selected device (`dockside.lastDevice`) is stored in the core
  state store instead of `PropertiesComponent`.
- `StreamDemand.fullRate()` returns a core `Handle` (`AutoCloseable`) instead of `com.intellij.openapi.Disposable`;
  `requestLongSide` the same.
- `PhoneScreens` (an application service) becomes a daemon-wide singleton, so two VS Code windows on one phone
  still share one `screenrecord`.
- `SimHelper.locate()` takes the helper path from the daemon's configuration (see
  [daemon-packaging](../foundations/daemon-packaging.md)) instead of the plugin's sandbox folder.
- `EmulatorGrpcSession` uses the IDE's bundled grpc and netty today; `core` declares its own `grpc-java`,
  `grpc-netty-shaded` and `protobuf` dependencies and generates the stubs from `emulator_controller.proto`.
- `Frame` holds a `BufferedImage`. For the daemon a frame keeps its encoded JPEG bytes too: sim-helper frames
  (simulator and decoded phone H.264) are forwarded to the webview without re-encoding, emulator RGB888 frames are
  encoded to JPEG once in the daemon. The `BufferedImage` is decoded lazily, only for consumers inside `core`
  (audits, screenshots, mirror).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `device.list` | request | `{ refresh?: boolean }` → `{ devices: DeviceDescriptor[], problems: string[] }` |
| `device.select` | request | `{ id: string }` → `{ device: DeviceDescriptor }` (boots it if not running, opens a session) |
| `device.boot` | request | `{ id: string }` → `{ device: DeviceDescriptor }` |
| `device.shutdown` | request | `{ id?: string }` → `{}` (selected device when omitted) |
| `device.touch` | request | `{ session: string, phase: "down"\|"move"\|"up", points: {x,y}[] }` → `{}` (fractions of the displayed frame) |
| `device.key` | request | `{ session: string, special?: "Enter"\|"Escape"\|"Backspace"\|"Tab"\|"Delete"\|"ArrowLeft"\|"ArrowRight"\|"ArrowUp"\|"ArrowDown", text?: string }` → `{}` |
| `device.button` | request | `{ session: string, button: "HOME"\|"BACK"\|"APP_SWITCH"\|"LOCK"\|"VOLUME_UP"\|"VOLUME_DOWN" }` → `{}` |
| `device.rotate` | request | `{ session: string, orientation: "PORTRAIT"\|"LANDSCAPE_LEFT"\|"PORTRAIT_UPSIDE_DOWN"\|"LANDSCAPE_RIGHT" }` → `{}` |
| `device.fold` | request | `{ angle: number, device?: string }` → `{}` (0 closed to 180 open; answers once the phone shows the screen for it) |
| `device.setViewport` | request | `{ session: string, width: number, height: number }` → `{}` (device pixels the webview paints) |
| `device.setPanelVisible` | request | `{ visible: boolean }` → `{}` (the panel shown or hidden; each frame socket feeds `StreamDemand.setShown` with it and its page's own visibility) |
| `device.startMirror` | request | `{ id: string }` → `{ session: string, device: DeviceDescriptor }` |
| `device.stopMirror` | request | `{}` → `{}` |
| `device.captureFull` | request | `{ session: string }` → `{ jpegBase64: string, rotation: number }` |
| `device/list` | event | `{ devices: DeviceDescriptor[], problems: string[] }` |
| `device/selected` | event | `{ device: DeviceDescriptor \| null, session: string \| null }` |
| `device/session` | event | `{ session?: { device: DeviceDescriptor, state: "starting"\|"streaming"\|"failed"\|"closed", message?: string, capabilities: SessionCapabilities, unfolded?: boolean } }` (no `session` when none is open; `unfolded` only for a phone that folds) |
| `device/activity` | event | `{ text: string \| null }` ("Booting iPhone 17 Pro…") |
| `device/frame` | binary frame (frame WebSocket) | header `{ session, seq, width, height, rotation }` + JPEG bytes |

`DeviceDescriptor` is `{ id, name, platform: "IOS"\|"ANDROID", osVersion, running }`; `SessionCapabilities` is
`{ interactive, multiTouch, rotation, buttons: HardwareButton[], backend }`. The frame WebSocket is described in
[daemon-protocol](../foundations/daemon-protocol.md); the webview connects to it directly with a token.

## VS Code surface

- The device part of the Dockside panel (`dockside.panel`, in the Secondary Side Bar), built with the
  [webview kit](../foundations/webview-ui.md): device picker, the two toolbar rows of `DevicePanel.kt`, the
  `<canvas>` screen, a status line.
- Commands: `dockside.selectDevice` (QuickPick of `device.list`), `dockside.refreshDevices`, `dockside.bootDevice`,
  `dockside.shutdownDevice`, `dockside.pressHome`, `dockside.pressBack`, `dockside.pressAppSwitch`,
  `dockside.pressLock`, `dockside.volumeUp`, `dockside.volumeDown`, `dockside.rotateDevice`, `dockside.foldDevice`,
  `dockside.mirrorToDevice`, `dockside.stopMirror`.
- Status bar item: the selected device name, click runs `dockside.selectDevice`.
- `onDidChangeVisibility` of the `WebviewView` → `device.setVisible`.

## Sub-features

- [x] **Device list, boot and shut down**: simulators (`simctl list`), AVDs and running emulators, adb phones,
  cabled iPhones (`devicectl`); problems shown when Xcode or the Android SDK is missing.
  - core: move `DeviceManager.refresh/select/startSelected/shutdownSelected/restartSelected` unchanged; replace the
    `PropertiesComponent` key with the core state store.
  - protocol: `device.list`, `device.select`, `device.boot`, `device.shutdown`; events `device/list`,
    `device/selected`, `device/activity`.
  - extension: picker in the webview (platform icon, "(off)" for stopped devices) and `dockside.selectDevice`
    QuickPick grouped by platform; *Shut Down Device* turns into *Start Device* when the selected one is off.
  - test: contract test that `device.list` returns `DeviceParsingTest`'s fixtures through the daemon; e2e: select a
    booted simulator and see `device/session` reach `streaming`.
  - done: `device.list`, `device.refresh`, `device.select` (boots a stopped device, as in the plugin, so there is no separate `device.boot`), `device.shutdown`; *Shut Down Device* turns into *Start Device* when the selected device is off (`dockside.startDevice` selects it again). Fixed in core: an Android emulator still read as running right after Shut Down (`emu kill` returns before it exits), so the plugin also kept showing *Shut Down*; the shutdown now waits for the process to end.
- [x] **iOS simulator frames through sim-helper**: JPEG frames at panel size (`maxSize`), quality changes, full
  resolution capture.
  - core: `SimHelperSession` keeps the JPEG bytes it reads from stdout and publishes them with the decoded image
    made lazy; `setViewportSize` still sends `maxSize`.
  - protocol: `device/frame` on the frame WebSocket (no re-encode), `device.setViewport`, `device.captureFull`.
  - extension: webview decodes with `createImageBitmap(new Blob([jpeg]))` and draws on a canvas, rotating by
    `rotation` quarter turns; sends its CSS size × `devicePixelRatio` as the viewport on resize.
  - test: `JpegFramesTest` and `ViewportTest` stay in Kotlin; a protocol test checks a frame header round-trip;
    manual frame-rate check (≥ 30 fps while scrolling a list).
  - done: in P0 (frame socket, spike A). `device.captureFull` is left for [recording](../understand/recording.md), its first user.
- [x] **Android emulator through gRPC**: `streamScreenshot` RGB888 at panel size, auth token from the discovery
  file, JWT-protected emulators reported as unavailable.
  - core: `EmulatorGrpcSession` with core's own grpc dependency; JPEG encoding of each published frame (quality
    0.8, ImageIO or libjpeg-turbo via TwelveMonkeys, to measure).
  - protocol: same `device/frame` as iOS (`rotation` 0, frames arrive rotated); `device/session` `failed` with the
    JWT message.
  - extension: nothing platform-specific.
  - test: `DeviceIntegrationTest` (emulator part) run against `core`; manual: emulator started outside Dockside
    with `-grpc-use-jwt` shows the message.
  - done: in P0; checked again as the main device and as the mirror.
- [x] **Physical Android phone (H.264)**: `screenrecord --output-format=h264` piped into
  `dockside-sim-helper --decode-h264`, restarted when it ends, screenshots when there is no video; input through
  `adb shell input`.
  - core: `PhoneScreens` as a daemon singleton; `AdbSession` unchanged.
  - protocol: `device/frame` (sim-helper JPEG forwarded); `capabilities.multiTouch = false`.
  - extension: hide pinch hints when `multiTouch` is false.
  - test: `PhoneScreenTest`; manual on a USB phone (not part of CI).
  - done: the same session code as the plugin; not tried, no phone at hand.
- [x] **Cabled iPhone, view only**: `--capture-device <udid>` frames, no input.
  - core: `SimHelperSession` with `viewOnly`, capabilities `interactive=false`.
  - protocol: `device/session.capabilities.interactive = false`.
  - extension: the screen shows a "view only" badge, ignores pointer and key events, buttons disabled.
  - test: `DevicectlTest`; manual with a cabled iPhone.
  - done: the screen takes no input and the toolbar shows a *View only* badge when `capabilities.interactive` is false. Not tried with a phone.
- [x] **Touch and multitouch**: press, drag, release as `down/move/up`; Alt-drag makes a two-finger pinch around
  the screen centre; positions are fractions of the displayed frame, mapped to native with `displayedToNative`.
  - core: unchanged (`DeviceManager.input` keeps the order; mirrored input still goes to the mirror session).
  - protocol: `device.touch`. Pointer moves are coalesced to one per animation frame in the webview; requests are
    sent as JSON-RPC notifications (no response) to keep latency low (see open questions).
  - extension: pointer events with `setPointerCapture`; `altKey` (Option on macOS) adds the mirrored point.
  - test: unit test of the webview's pointer → fraction mapping for the four rotations (same cases as
    `Geometry.kt`); manual tap, scroll and pinch on a map.
  - done: in P0; touch goes over the frame socket, not JSON-RPC (the open question on latency). The screen's tooltip says Option-drag pinches when the device has multitouch.
- [x] **Keyboard**: special keys (`SpecialKey`) and typed text; the simulator gets HID usages (`HidKeys`, or `type`
  for the Mac layout), the emulator `sendKey`, phones `input text`.
  - core: unchanged.
  - protocol: `device.key` with `special` or `text`.
  - extension: the canvas is focusable; `keydown` maps `Enter`, `Escape`, `Backspace`, `Tab`, `Delete` and arrows;
    printable characters go as `text` from `beforeinput`/`keydown` (`key.length === 1`, no Ctrl/Cmd). VS Code
    keybindings must not steal keys while the screen has focus (see open questions).
  - test: manual: type into the example app's search field, Backspace and Enter.
  - done: in P0 (`device.key`).
- [x] **Clipboard shortcuts**: ⌘A, ⌘C, ⌘X and ⌘V on the screen act in the app's text field, with the Mac's clipboard.
  Only when pressed: a background sync would send all that is copied on the Mac, passwords too, to the device.
  - core: `DeviceSettingsService.edit`, `DeviceSession.edit`. A paste first writes the device's clipboard. iOS
    lets an app paste only what it copied itself, or asks the person, which the simulator cannot; so the connected app is
    asked to copy the text (`copyText` in `runtime-js/src/clipboard.ts`), and elsewhere the answer says to choose Paste by
    hand. An Android phone's clipboard is out of reach, so there a paste types the text, and copying says why it cannot.
    A cut copies first, and deletes the text once the Mac's clipboard has it. When a copy leaves the clipboard as it was,
    it is done again over a text of Dockside's own, which tells the same text copied twice (it takes 2 to 3 s) from none.
  - protocol: `deviceSettings.edit`, which like the keys starts in the order it was sent, with `key`; answers with how
    many characters were `copied`, a `problem`, or neither after another shortcut that worked. The daemon asks for the
    clipboard (`editor.readClipboard`, `editor.writeClipboard`) when the shortcut has its turn, so ⌘V right after ⌘C
    pastes what was copied, and keys typed after it wait.
  - extension: `dockside.editOnDevice`. The page holds touches back until the keys and shortcuts before them are answered
    (`webview/device/inputOrder.ts`), as touches take the shorter way. Plugin: `DeviceEditAction`, with the IDE's keymap.
  - A test being recorded takes a paste as typed text; it does not record the other three.
- [x] **Files onto the device**: files dropped on the screen, or chosen with *Send files to device…*, are added where the
  app's pickers find them. Nothing on the device is overwritten.
  - core: `SendFiles`. On a simulator photos, videos and contacts go in with `simctl addmedia`; anything else, and
    what it refuses, is copied to the folder behind On My iPhone (or iPad) in the Files app. On Android `adb push` puts them in Pictures, Movies
    or Download, and the media index is told. Not on a physical iPhone, and no folders.
  - protocol: `deviceSettings.sendFiles`, which answers with where they went.
  - extension: `dockside.sendFilesToDevice`. The page is given the bytes of a file dropped from the Finder, not its path, so
    these go through a temporary folder (200 MB at most). Shift must be held: without it VS Code
    stops the page's events while files are dragged across its window.
    Plugin: `DeviceDrop`, from the Finder and the Project view.
  - agents: `rn_send_file`, left out of the list (`rn_more_tools`).
- [x] **Hardware buttons**: Home, Back, Recent apps, Lock, Volume up, Volume down, shown only when the session's
  `capabilities.buttons` has them.
  - core: unchanged; `FlowRecorder.onButton` and the timeline note stay in core and are called by the daemon's
    `device.button` handler (today the panel calls them).
  - protocol: `device.button`.
  - extension: toolbar buttons and the `dockside.press*` commands.
  - test: manual on both platforms (Back only on Android).
  - done: Volume up and down added to the toolbar; `dockside.press*` and `dockside.volume*` commands; the daemon notes each press in the timeline and the flow recorder, as the panel does.
- [x] **Rotation**: next orientation clockwise; iOS frames stay portrait and carry `rotation`, emulator frames come
  rotated.
  - core: the current orientation is kept per session in core (today in `DevicePanel.orientation`).
  - protocol: `device.rotate`; frames carry `rotation`.
  - extension: *Rotate* button, enabled when `capabilities.rotation`; the canvas swaps width and height.
  - test: manual: rotate on both, tap a button in landscape and check it lands.
  - done: `device.rotate` also takes `turns` (quarter turns from the current orientation, kept per session in the daemon), used by the toolbar and `dockside.rotateDevice`.
- [x] **Fold and unfold the iPhone Duo**: a *Fold* menu (Closed, Half Open, Open), shown only for a phone that folds.
  - device: the simulator has a framebuffer for each of its two screens. `sim-helper` moves the hinge the way Device Hub
    does (`hinge-slider-control`), shows the screen that is lit and sends touches to it. CoreSimulator does not say which one
    is lit, `devicectl device info displays` does: it is asked when the dark screen presents a frame, so folds made in
    Device Hub are followed too.
  - a hinge that stopped half way about a second ago does not change screens when it is then closed: the helper moves it
    back a little and tries again.
  - the inner framebuffer lies on its side: one more quarter turn in the frame's `rotation`.
  - core: `DeviceSession.unfolded` and `fold(angle)`; protocol: `device.fold`, `unfolded` of the session.
  - agents: `rn_fold`, left out of the list (`rn_more_tools`).
  - not on foldable Android emulators.
- [x] **StreamDemand: webview visibility → 2 fps**: full rate only while a Dockside device view is visible, or a
  holder (recording, motion watch) asked for it.
  - core: `StreamDemand` unchanged apart from the `Handle` type.
  - protocol: `device.setVisible { window, visible }`; `window` is the workspace folder URI plus the view id.
  - extension: `WebviewView.onDidChangeVisibility` and the panel's `onDidChangeViewState`; `retainContextWhenHidden`
    stays off for the device view, so a hidden view also stops decoding (see open questions).
  - test: `StreamDemandTest`; e2e test that hides the view and sees the frame rate fall to about 2 fps.
  - done: the panel is a webview view with the context retained, so a hidden panel keeps running: the extension posts `view/visible` from `onDidChangeVisibility` (another view in front, or the side bar closed), and the page sends `visible` on each frame socket. The extension also sends `device.setPanelVisible` from the same event, when the page is rendered for a running daemon, and when the panel closes: a socket counts as showing the device only while the panel is shown and its page says it is visible (`FrameServer`). On a CI runner the hidden page sometimes never sent its `visible: false` (no message in 10 seconds, about 2 runs in 5), so the stream stayed at full rate; the extension's own call does not depend on the page. `device.getState.fullRate` shows the result; `FrameServerTest` checks the rule.
- [x] **Two devices side by side**: *Mirror to Another Device* boots a second device (other platform allowed) and
  shows it beside the first, input mirrored (taps by element, see
  [mirror-and-test-recording](mirror-and-test-recording.md)).
  - core: `DeviceManager.startMirror/stopMirror/mirrorInput` unchanged.
  - protocol: `device.startMirror`, `device.stopMirror`; a second `device/session` with `role: "mirror"`; frames
    distinguished by `session`.
  - extension: the webview shows two canvases in a row (column when narrow), each with its own status; the chooser
    is a QuickPick listing "name · platform (boots it)".
  - test: manual: iOS simulator + Android emulator, tap through the example app's tabs on the main one.
  - done: `device.startMirror`, `device.stopMirror`, event `device/mirror`, `device.getState.mirror`; the second screen comes from the frame socket's `mirror` slot; commands `dockside.mirrorToDevice` and `dockside.stopMirror`. Input is mirrored by position (`DeviceManager.input`); mirroring taps by element is part of [mirror-and-test-recording](mirror-and-test-recording.md).

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md): `device/**`, `util` and the logger and state
  store abstractions.
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md): JSON-RPC control channel and the binary frame
  WebSocket.
- [foundations/daemon-packaging.md](../foundations/daemon-packaging.md): where `dockside-sim-helper` and the gRPC
  libraries ship.
- [foundations/extension-shell.md](../foundations/extension-shell.md): Dockside panel, status bar, daemon lifecycle.
- [foundations/webview-ui.md](../foundations/webview-ui.md): webview kit, toolbar, theming, message bus.
- [foundations/settings.md](../foundations/settings.md) and [foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`, with the app installed (see [run.md](run.md)):

1. Open VS Code on the repository, open the Dockside view. The picker lists the booted iOS simulator and the
   Android emulator; a missing SDK shows its reason.
2. Pick the iOS simulator. Frames appear within 2 s; scroll the home list, tap a tab, type into a text field,
   press Home, Lock, Volume up. Alt-drag on a map or image zooms.
3. Rotate twice: the image turns, a tap on a button in landscape hits it.
4. Pick the Android emulator: the same steps plus Back and Recent apps.
5. Collapse the Dockside view: the daemon log shows the stream at about 2 fps; reopen it: full rate again.
6. *Mirror to Another Device* → the emulator: both screens show, a tap on a tab on the simulator changes the tab
   on the emulator.
7. *Shut Down Device* on the emulator, then *Start Device*: it boots and streams again.

Results (`vscode/test/integration/suite/index.cjs`), iPhone 17 simulator mirrored to the Android emulator, then
the other way round, 26 of 26 each:

- "lowers the stream to 2 fps while the panel is hidden, and back when it is shown" (5): a file opened over the
  panel lowers the rate, showing the panel brings it back.
- "presses hardware buttons, rotates and types on the device" (2–4): volume buttons, a quarter turn each way,
  a special key.
- "mirrors to …, then stops" (6): the second device streams, `device/mirror` follows the start and the stop.
- "shuts the device down, and Start Device boots it again" (7).
- By hand in VS Code (with argent): the picker, the two toolbars, the iPhone streaming, *Mirror to Another
  Device* showing the emulator beside it, *Stop Mirroring*. Taps and typing on the screen were not tried again
  by hand after the screen became its own component (two screens); the code that sends them did not change.

## Gaps, risks, open questions

- Input latency through `postMessage` → extension host → stdio JSON-RPC → daemon is longer than Swing's in-process
  call. Measure; if moves lag, send input over the frame WebSocket (the webview already holds it) instead of the
  control channel.
- JPEG encoding of emulator RGB888 frames in the JVM costs CPU at 60 fps; alternative: ask gRPC for PNG (larger)
  or encode with a native library. To measure in P0.
- Keys in a focused webview: VS Code's keybindings run before the webview gets the key for some chords. Check which
  keys reach the webview (Tab, Escape, arrows) and whether a `when` context such as `dockside.deviceFocused` is
  needed to release them.
- A webview view that is hidden is disposed unless `retainContextWhenHidden` is set; the frame WebSocket must
  reconnect fast when the view comes back. Not verified with Context7 yet. (The socket itself opens in 2–9 ms in
  the spike; the page rebuild time was not measured.)
- Frames in a webview: **verified** ([spike-results.md](../foundations/spike-results.md), Spike A). Panel and view draw iOS simulator frames at
  60 fps from the frame WebSocket, full size (1260x2736) and half size, decode ~4–5 ms per frame. With the machine
  busy (an Xcode build running) full size dropped to ~50 fps drawn while half size stayed at 56–59 fps, so keep
  half size as the default. Android emulator frames and touch latency were not part of the spike.
- The secondary sidebar and drag between containers are user choices; the default location (sidebar vs panel) is
  still to decide.
- Linux and Windows: no iOS; the Android parts work, but `dockside-sim-helper` (H.264 decode for phones) is
  macOS-only, so phones fall back to `screencap` screenshots there.
