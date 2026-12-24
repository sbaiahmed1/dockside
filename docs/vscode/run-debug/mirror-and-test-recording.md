# Mirror and test recording

**Phase:** P3 · **Status:** done

## Goal

Two features that sit on the device's input stream. **Mirror**: with a second device shown next to the first (see
[device.md](device.md)), each press on the main device is repeated on the mirror by meaning (the same element,
found by testID, by where in the code it was created, or by its place in the tree), lists are kept scrolled the
same, typing follows, and the mirror is marked out of sync with a *Resync* link when it cannot keep up. **Test
recording**: taps, swipes, typing and hardware buttons on the device view are recorded as a Maestro flow in
`.maestro/`, and a flow can be played back on the device through Dockside's own input (Maestro itself is not
needed). Both services (`MirrorService`, `FlowRecorder`) and their runtime parts come from `core` and `runtime-js`
unchanged; the extension adds the toggles, the save prompt and the out-of-sync bar.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/testing/MirrorService.kt` (`MirrorSync` InSync / OutOfSync(reason);
  `onTouch`, `onKey`, `resync`, `idle`; presses reported by the main app through the runtime's Pressability hook,
  found on the mirror by testID, source chain or tree position; waits for the mirror to be on the same screen
  (`currentRoute`, `navigateTo`, `waitForScreen`); scrolls streamed every frame (`pumpScrolls`); taps on what React
  does not draw go by component, label or position; calls over the direct socket to each runtime),
  `testing/FlowRecorder.kt` (`Step` TapOn(text | id | point, long) / InputText / EraseText / PressKey / Swipe /
  AssertVisible; `start`, `stop`, `onTouch` (describes the element under the finger with `describeAt`), `onKey`,
  `onButton`; `yaml(appId)`; `parse`; `flowsDir()` = `<app root>/.maestro`; `save(name)`; `run(steps, progress)`
  finds elements with `findElement` and plays them through Dockside's input; `maestro()` locates the CLI).
- Device: `plugin/src/main/kotlin/dev/dockside/device/DeviceManager.kt` (`startMirror`, `stopMirror`, `mirrorInput`;
  input queue that repeats non-tap input on the mirror).
- Runtime: `plugin/src/main/kotlin/dev/dockside/runtime/RuntimeSockets.kt` (direct socket per runtime).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (*Mirror to Another Device* toggle with a "Mirror To"
  chooser, sync bar with *Resync*, `MirrorService.onTouch/onKey` and `FlowRecorder.onTouch/onKey` called on every
  input; *Record Test* toggle, "Name of the flow (saved in .maestro/):" prompt, the saved file opened; *Run Test…*
  file chooser on `.maestro/*.yaml`, status "<file> passed (N steps)" or "failed: …").
- runtime-js: `runtime-js/src/mirror.ts` (handlers `mirrorObserve`, `mirrorPressHookDiagnostics`,
  `mirrorWatchScrolls`, `mirrorReleaseScrolls`, `mirrorScrollsOnScreen`, `mirrorSitesOnScreen`, `mirrorElementAt`,
  `mirrorCandidates`, `mirrorLocate`, `mirrorScrollAt`, `mirrorScrollLike`, `mirrorScrollsAt`, `mirrorScrollStates`,
  `mirrorScrollFollow`), `runtime-js/src/testing.ts` (handlers `describeAt`, `findElement`, `localNotification`).
- Example flows: `examples/expo-app/.maestro/flow-app.yaml`, `examples/expo-app/.maestro/floris.yaml`.
- Tests today: `plugin/src/test/kotlin/dev/dockside/testing/FlowRecorderTest.kt`, `runtime-js/test/mirror.test.ts`.

## Core work

- Both services lose `@Service` and `Project`. `FlowRecorder.flowsDir` uses the app root from the context.
- Today the panel calls `MirrorService.onTouch/onKey` and `FlowRecorder.onTouch/onKey/onButton` next to sending the
  input. In the daemon these calls move into the `device.touch`, `device.key` and `device.button` handlers for the
  main session, so every client (VS Code, MCP) gets them.
- `FlowRecorder.maestro()` reads `System.getenv("PATH")`; it uses the core PATH probe instead.
- File choosers and input dialogs move to the extension.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `mirror/sync` | event | `{ state: "inSync"\|"outOfSync", reason?: string }` |
| `mirror.resync` | request | `{}` → `{}` |
| `test.startRecording` | request | `{}` → `{}` |
| `test.stopRecording` | request | `{}` → `{ steps: number, yaml: string }` |
| `test.save` | request | `{ name: string }` → `{ file: string }` (in `<app root>/.maestro/`) |
| `test.run` | request | `{ file: string } \| { yaml: string }` → `{ passed: boolean, log: string[] }` |
| `test/recording` | event | `{ recording: boolean, steps: number }` |
| `test/progress` | event | `{ text: string }` ("Running flow-app.yaml: tapOn …") |

`device.startMirror` and `device.stopMirror` are in [device.md](device.md).

## VS Code surface

- Device view toolbar overflow (⋯): *Mirror to Another Device* (toggle), *Record Test* (toggle, shows a red dot while
  recording), *Run Test…*.
- Under the mirror canvas: a warning bar with the reason and a *Resync* link when `mirror/sync` is `outOfSync`.
- Commands: `dockside.mirrorToDevice`, `dockside.stopMirror`, `dockside.resyncMirror`, `dockside.recordTest`,
  `dockside.stopRecordingTest`, `dockside.runTest` (QuickPick of `.maestro/*.yaml` via `workspace.findFiles`, or the
  active editor's file when it is a flow).
- After stop: `showInputBox({ prompt: "Name of the flow (saved in .maestro/)", value: "flow" })`, then open the saved
  file with `showTextDocument`.
- CodeLens *Run on Device* at the top of `.maestro/*.yaml` files (optional, see open questions).
- Status bar while a test runs: progress text; result as an information or error message.

## Sub-features

- [x] **Mirrored taps by element**: presses reported by the main app repeated on the mirror's same element; taps on
  native-only UI by component, label or position.
  - core: `MirrorService` unchanged; called from the daemon's input handlers.
  - protocol: none beyond `device.touch` (main session).
  - extension: none.
  - test: `runtime-js/test/mirror.test.ts`; manual on iOS + Android.
  - done: `DeviceDomain.touched` sends every touch on the main device (from `device.touch` or the frame socket) to
    `MirrorService.onTouch`, `FlowRecorder.onTouch` and the timeline; the touch itself goes to the main device only
    (`DeviceManager.input(mirror = false)`). By hand, a tap on "Android, iOS, and web support" on the iPhone
    expanded the same row on the emulator, where "Images" sat at that place.
- [x] **Same screen before a press**: the mirror is navigated to the main app's route before the tap.
  - core: `sameScreen`, `navigateTo`, `waitForScreen` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: navigate on the main device quickly, the mirror follows.
  - done: core unchanged. By hand, Resync took the emulator from Home to the iPhone's `/explore`.
- [x] **Scroll sync**: list positions streamed from the main app, no gesture replay.
  - core: `pumpScrolls` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: fling the home list on one platform, the other stops on the same row.
  - done: core unchanged. By hand, Resync scrolled the emulator's Shop list back to the iPhone's position; a fling
    followed row by row was not checked by hand.
- [x] **Typing mirrored**: keys after a tap wait for that tap.
  - core: `MirrorService.onKey`.
  - protocol: `device.key`.
  - extension: none.
  - test: manual.
  - done: `device.key` already went through `MirrorService.onKey` (`mirroring()` in `DeviceDomain`); not checked
    by hand here.
- [x] **Out of sync and Resync**: the bar shows why; Resync brings the mirror to the main device's screen and
  scroll positions.
  - core: `sync`, `resync`.
  - protocol: `mirror/sync`, `mirror.resync`.
  - extension: warning bar under the mirror canvas; `dockside.resyncMirror`.
  - test: contract test that a forced out-of-sync emits `mirror/sync`.
  - done: `mirror/sync` `{ inSync, reason? }` and `mirror.getSync` (for a view opened later); the bar sits under the
    mirror canvas with the reason (ellipsized, full text in the tooltip) and a *Resync* link. The daemon test
    checks `mirror.getSync` reads in sync with no mirror; the integration check (with `DOCKSIDE_E2E_MIRROR`) that a
    new mirror is in sync and Resync is accepted; the bar itself by hand.
- [x] **Record a Maestro flow**: taps (by testID, then text, then point), long presses, swipes, typed text and
  erasing merged, keys, Back and other buttons.
  - core: `FlowRecorder.start/stop/onTouch/onKey/onButton/yaml`.
  - protocol: `test.startRecording`, `test.stopRecording`, `test/recording`.
  - extension: toggle, recording indicator.
  - test: `FlowRecorderTest` on `core`.
  - done: the integration check records two taps, "ab", "c" and Backspace through `device.touch` and `device.key`
    and finds two `tapOn`, `inputText: "abc"` and `eraseText: 1`. A daemon test sends a swipe over the frame
    socket while recording and expects one step (it failed before the routing fix). The Record Test toggle (a
    beaker) sits in the device toolbar; the status bar shows "● Test · N steps" while recording.
- [x] **Save to `.maestro/`**: named file, opened in the editor.
  - core: `save(name)`.
  - protocol: `test.save`.
  - extension: InputBox, `showTextDocument`.
  - test: e2e: record two taps, save, the file exists with `appId` and two `tapOn` steps.
  - done: `test.save` answers `{ file }` or `{ error }` ("Give the flow a name.", "Nothing was recorded.");
    `test.flowsDir` gives the folder. By hand, two taps on the device view saved `check.yaml` with
    `tapOn: "click me"` and `tapOn: id: "tab-explore"`, opened in the editor.
- [x] **Run a flow through Dockside's input**: the steps Dockside writes and simple hand-written ones; elements
  found with `findElement`; pass or fail with a log.
  - core: `parse`, `run`.
  - protocol: `test.run`, `test/progress`.
  - extension: QuickPick or the active file; progress in the status bar; result message with *Show Log*.
  - test: e2e: run `examples/expo-app/.maestro/flow-app.yaml` on the simulator; it passes.
  - done: `dockside.runTest` takes a file, the active `.maestro` file, or a QuickPick of `**/.maestro/*.yaml`; a
    run button in the editor title of `.maestro/*.yaml` files and in the device toolbar. Progress in the status bar,
    the result as a message with *Show Log* (the "Dockside Tests" output channel). By hand, "check.yaml passed
    (2 steps)"; the integration check plays a recorded flow and expects a failing one to fail.

## Depends on

- [device.md](device.md) (sessions, input, the second device), [router.md](router.md) (routes used to keep screens
  the same), [run.md](run.md) (both apps running from the same Metro).
- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md), [foundations/editor-integration.md](../foundations/editor-integration.md)
  (CodeLens).

## Acceptance

On `examples/expo-app`:

1. Run App on the iOS simulator, then *Mirror to Another Device* → the Android emulator (the app is installed there
   once with Run App on it first). Both screens show.
2. Tap through the tabs, open a shop item, type in a field: the emulator does the same. Fling the home list: the
   emulator's list stops on the same row.
3. Navigate on the emulator by hand so it differs: the bar "out of sync" appears; *Resync* brings it back.
4. Stop mirroring. *Record Test*, tap two tabs and type a text, stop, name it `check`:
   `examples/expo-app/.maestro/check.yaml` opens with `tapOn` and `inputText` steps.
5. *Run Test…* → `check.yaml`: the steps play on the device and "check.yaml passed" shows. Run
   `examples/expo-app/.maestro/flow-app.yaml` the same way.
6. Repeat 4–5 on the Android emulator.

## Settled during the work

- Touches reach the mirror and the recorder in the daemon, for every client: `DeviceDomain.touched` is called by
  the `device.touch` handler and by the frame socket's `onTouch` (main slot). Before the fix, frame-socket touches
  (all the device view's) were mirrored by position and never recorded; the integration checks, which send
  `device.touch`, could not see it.
- The mirror service starts with the first mirror (as the JetBrains device panel does), so the first tap already
  goes by element; `mirror/sync` is sent from then on.
- Added beyond the table: `mirror.getSync`, `test.getState` (for a view opened during a recording) and
  `test.flowsDir`. `mirror/sync` is `{ inSync: boolean, reason? }` rather than a state string.
- Failures are answered as `{ error }` in the result, like the other domains: "Nothing was recorded.", "Give the
  flow a name.", "No device is running. Select one first.", "The flow has no steps Dockside can play.".
- Record Test and Run Test are device toolbar buttons rather than overflow items; `dockside.toggleTestRecording`
  is there for keybindings.
- A run button in the editor title of `.maestro/*.yaml` files instead of a CodeLens; no test controller (parity
  first).
- The sync bar's column may shrink (`min-width: 0`): a long reason no longer squeezes the main device's screen.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "records taps and typing as a Maestro flow, saves it to .maestro,
  and plays flows on the device", usual skip filter): iOS (iPhone 17) 12 passed, Android (Medium_Phone_API_37.0)
  12 passed. With `DOCKSIDE_E2E_MIRROR`, the device check also mirrors, reads in sync, resyncs and stops.
- **Daemon tests**: 60 of 60 pass, among them the testing domain without a device and the frame-socket recording.
- **By hand** (VS Code 1.149.1, iPhone 17 mirrored to Medium Phone API 37.0, both apps from the same Metro):
  1. *Mirror to Another Device* lists the emulator; both screens show side by side.
  2. Taps follow by element (the expanded row above); Shop on the iPhone opens Shop on the emulator.
  3. With the emulator's Shop list scrolled away by hand, a tap on Apple's heart on the iPhone shows "Out of sync:
     skipped: Pressable is off the mirror's screen"; *Resync* scrolls the emulator back and clears the bar.
  4. *Record Test*, two taps on the device view: "Test · 2 steps"; stop, name `check`: `check.yaml` opens with the
     two `tapOn` steps.
  5. *Run Test on Device…* on `check.yaml`: "check.yaml passed (2 steps)" with *Show Log*.
  6. *Stop Mirroring* returns to one screen.

## How flows are read and played

- `core/…/testing/FlowYaml.kt` reads the common Maestro commands. Any other command, option or header key becomes
  `Step.Unsupported` with its line, and a flow that has one is not played: leaving a step out could let a broken app pass.
- `core/…/testing/FlowPlayer.kt` looks for elements in the platform's accessibility tree, where Maestro looks too, with
  Maestro's rules: the whole text, or a regular expression for all of it, in any case. The app's React tree (`findElement`) is
  asked only on a device whose own tree cannot be read, since it also has the screens that lie under the one shown.
- The platforms join the texts inside a button into one label ("Forward, Settings"). A recorded flow has the text that was
  tapped, so one part of a label is enough when nothing has the whole text; the log then says what Maestro needs.
- While a person records, the screen is read all the time, and a tap gets the test ID or the text of the element under it as
  the platform had it before the tap, if no other element on the screen has the same; otherwise it is a point. A tap within
  about half a second of the one before is named from React's tree instead, as the screen was not read again yet.
- An agent's step that names several elements is refused with the list of them. A saved flow plays on the first, as in Maestro.
- `Flow.warning`: a flow without a check says so when it is saved, in both editors and to an agent.
- `assertRequest` and `assertNoRequest` (`network/RequestWait.kt`, as in `rn_await_request`) are Dockside's own. A file has them
  behind `# dockside: `, since Maestro stops at a command it does not know. They look from the last step that did something
  on, and `assertNoRequest` for 3 s more unless `timeout` says otherwise; right after `launchApp` it is refused, as the app's first requests are not seen.
- `launchApp` takes `arguments`, a map in a block. As in Maestro, a number, `true` or `false` keeps its type when it has no
  quotes; anything else, and all in quotes, is a text. A `launchApp` without them starts the app without any, whatever Run App
  gave it, so that a test plays the same in CI.
- `${NAME}` in a text to type, an element's text or ID, or a link is a secret's name (`secrets/Secrets.kt`), as Maestro takes it with `-e NAME=value`.

## Gaps, risks, open questions

- Mirror latency ("time from finger up to mirrored tap", `MirrorService.lastLatencyMs`) is not measured against the
  JetBrains numbers yet.
- Core heuristics, shared with JetBrains: an element covered by an overlay (a row under the Android tab bar) counts
  as visible, so the mirror taps the overlay and stays "in sync"; a tap with no reported press that finds nothing
  on the mirror is skipped without marking it out of sync; Resync restores the screen and scroll positions, not app
  state (a favourite set on one device only stays so).
- The out-of-sync bar is checked by hand only; the integration mirror check needs `DOCKSIDE_E2E_MIRROR` and a second
  device.
- Running with the real Maestro CLI (`maestro test`) is not offered, as in the plugin; a test controller listing
  `.maestro/` flows in the Testing view is left out for parity.
