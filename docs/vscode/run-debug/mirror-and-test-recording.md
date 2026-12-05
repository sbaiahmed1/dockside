# Mirror and test recording

**Phase:** P3 · **Status:** not started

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

- [ ] **Mirrored taps by element**: presses reported by the main app repeated on the mirror's same element; taps on
  native-only UI by component, label or position.
  - core: `MirrorService` unchanged; called from the daemon's input handlers.
  - protocol: none beyond `device.touch` (main session).
  - extension: none.
  - test: `runtime-js/test/mirror.test.ts`; manual on iOS + Android.
- [ ] **Same screen before a press**: the mirror is navigated to the main app's route before the tap.
  - core: `sameScreen`, `navigateTo`, `waitForScreen` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: navigate on the main device quickly, the mirror follows.
- [ ] **Scroll sync**: list positions streamed from the main app, no gesture replay.
  - core: `pumpScrolls` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: fling the home list on one platform, the other stops on the same row.
- [ ] **Typing mirrored**: keys after a tap wait for that tap.
  - core: `MirrorService.onKey`.
  - protocol: `device.key`.
  - extension: none.
  - test: manual.
- [ ] **Out of sync and Resync**: the bar shows why; Resync brings the mirror to the main device's screen and
  scroll positions.
  - core: `sync`, `resync`.
  - protocol: `mirror/sync`, `mirror.resync`.
  - extension: warning bar under the mirror canvas; `dockside.resyncMirror`.
  - test: contract test that a forced out-of-sync emits `mirror/sync`.
- [ ] **Record a Maestro flow**: taps (by testID, then text, then point), long presses, swipes, typed text and
  erasing merged, keys, Back and other buttons.
  - core: `FlowRecorder.start/stop/onTouch/onKey/onButton/yaml`.
  - protocol: `test.startRecording`, `test.stopRecording`, `test/recording`.
  - extension: toggle, recording indicator.
  - test: `FlowRecorderTest` on `core`.
- [ ] **Save to `.maestro/`**: named file, opened in the editor.
  - core: `save(name)`.
  - protocol: `test.save`.
  - extension: InputBox, `showTextDocument`.
  - test: e2e: record two taps, save, the file exists with `appId` and two `tapOn` steps.
- [ ] **Run a flow through Dockside's input**: the steps Dockside writes and simple hand-written ones; elements
  found with `findElement`; pass or fail with a log.
  - core: `parse`, `run`.
  - protocol: `test.run`, `test/progress`.
  - extension: QuickPick or the active file; progress in the status bar; result message with *Show Log*.
  - test: e2e: run `examples/expo-app/.maestro/flow-app.yaml` on the simulator; it passes.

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

## Gaps, risks, open questions

- Mirror correctness depends on low input latency to the main device and quick runtime calls to both; the extra hop
  through the extension host (see [device.md](device.md)) must not make presses arrive late on the mirror. Measure
  "time from finger up to mirrored tap" (`MirrorService` keeps it for tests) against the JetBrains numbers.
- A CodeLens on Maestro YAML files and a test controller (`vscode.tests.createTestController`) listing `.maestro/`
  flows in the Testing view would be natural in VS Code; not in the JetBrains plugin. Decide whether P3 includes it.
- Running with the real Maestro CLI (`maestro test`) when installed is not offered today either; keep parity first.
