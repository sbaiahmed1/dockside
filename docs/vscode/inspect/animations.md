# Animations

**Phase:** P3 · **Status:** not started

## Goal

An Animations view slows Reanimated's animations down (1×, 0.5×, 0.25×, 0.1×), pauses them, steps paused
animations by one or ten frames (1/60 s each), and puts everything back with **Normal**. On Android it can also
slow the system's own animations (screen transitions, native-driven Animated) through the animation scale. A
second part shows the touch areas of Gesture Handler detectors and React Native touchables on the device: the
view's frame, the area grown by `hitSlop`, small targets and disabled ones marked, listed with their size;
double-clicking one opens the code that creates it. Same as the JetBrains Animations tab.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/overlay/AnimationService.kt` (`ClockState` (speed, paused,
  frames, error), `setSpeed` (+ Android animation scale 1/speed clamped 0.1–10 when `slowNative`), `setPaused`,
  `step(frames)` with `FRAME_MILLIS = 1000/60`, `reset`, speed re-applied 1.5 s after a reload (`onConnect`),
  `TouchArea` (frame, hit, kind, gestureHandler, enabled, name, sizes, site), `showTouchAreas` polling every
  700 ms, `refreshTouchAreas`, `location(area)`, `parseClock`, `parseAreas`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/AnimationsPanel.kt` (Speed buttons from `SPEEDS = 1.0, 0.5, 0.25,
  0.1`, Pause / Resume, Next Frame, +10 Frames, Normal, "Slow Android's native animations too" checkbox, "Show
  touch areas on the device" checkbox, touch area list with "W × H" and "touch area W × H", double-click opens
  code, status "Animations run at normal speed.")
- UI: `plugin/src/main/kotlin/dev/dockside/ui/OverlayPainters.kt` (touch area colours: normal, small, disabled)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`setAnimationScale`)
- runtime-js: `runtime-js/src/overlays.ts` (`animationClock` worklet on Reanimated's UI runtime through
  `runOnUISync` / `executeOnUIRuntimeSync` / `runOnUI`, "This app does not use Reanimated."; `touchAreas`,
  `gestureKinds`, `grow`)
- Tests: `plugin/src/test/kotlin/dev/dockside/overlay/OverlaysTest.kt`, `runtime-js/test/overlays.test.ts`

## Core work

`AnimationService` moves to `core` as is (`Project` → `DocksideContext`; `DeviceManager`, `DeviceSettingsService`
and `RuntimeBridge.onConnect` are already core services after extraction). `slowNative` becomes a setting read
from the daemon's settings snapshot. Touch-area polling runs only while a client asked for it.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `animation.setSpeed` | request | `{ speed: number }` → `ClockState` |
| `animation.setPaused` | request | `{ paused: boolean }` → `ClockState` |
| `animation.step` | request | `{ frames: number }` → `ClockState` |
| `animation.reset` | request | `{}` → `ClockState` |
| `animation.setSlowNative` | request | `{ on: boolean }` → `{}` |
| `animation/clock` | event | `ClockState` = `{ speed, paused, frames, error?: string }` |
| `touchAreas.show` | request | `{ on: boolean }` → `{}` |
| `touchAreas.open` | request | `{ id: number }` → `{ file, line, column } \| null` |
| `touchAreas/list` | event | `{ areas: [{ id, frame: NormalizedRect, hit: NormalizedRect, kind, gestureHandler, enabled, name, width, height, hitWidth, hitHeight }] }` |

## VS Code surface

- Webview view `dockside.animations`: speed segmented control, Pause / Resume, Next Frame, +10 Frames, Normal,
  the Android checkbox (hidden on iOS), status line, touch areas checkbox and list.
- Commands: `dockside.animations.pause`, `dockside.animations.step`, `dockside.animations.normal`,
  `dockside.animations.speed` (QuickPick of the four speeds), `dockside.touchAreas.toggle`.
- Setting: `dockside.animations.slowAndroidNative` (boolean, default `true`).
- Device view: touch-area overlay layer (frame outline, `hitSlop` area dashed, colours as `OverlayPainters`).
- Editor: `showTextDocument` on double-click of a touch area.

## Sub-features

- [ ] **Speed**: 1×, 0.5×, 0.25×, 0.1× for every Reanimated animation.
  - core: `setSpeed` → `animationClock { speed }`.
  - protocol: `animation.setSpeed`, `animation/clock`.
  - extension: segmented buttons; the error text ("This app does not use Reanimated.") shown in the status.
  - test: `runtime-js/test/overlays.test.ts` covers the worklet; e2e on the dev lab's animated element.
- [ ] **Slow Android's native animations too**.
  - core: `nativeScale` via `DeviceSettingsService.setAnimationScale` (Android only; reset to 1 when turned off).
  - protocol: `animation.setSlowNative`.
  - extension: checkbox bound to the setting; hidden when the selected device is iOS.
  - test: e2e on the Android emulator reads `settings get global animator_duration_scale` after 0.25×.
- [ ] **Pause / Resume**.
  - core: `setPaused`; the state keeps the speed to resume at (`parseClock`).
  - protocol: `animation.setPaused`.
  - extension: button label switches.
  - test: Kotlin `parseClock` tests stay.
- [ ] **Step frames**: Next Frame, +10 Frames (pauses first).
  - core: `step(frames)`.
  - protocol: `animation.step`.
  - extension: buttons; frame counter in the status.
  - test: e2e: pause, step 10, compare two screenshots differ.
- [ ] **Normal**: full speed, running, Android scale back to 1.
  - core: `reset`.
  - protocol: `animation.reset`.
  - extension: button; also called when the extension deactivates if the clock is not normal.
  - test: contract test.
- [ ] **Survives reload**: the chosen speed is put back after a JS reload.
  - core: `onConnect` handler with the 1.5 s delay.
  - protocol: `animation/clock` after re-apply.
  - extension: none.
  - test: e2e: set 0.25×, Reload JS, the status still says 0.25×.
- [ ] **Touch areas on the device**: frames, `hitSlop` areas, small and disabled targets.
  - core: `showTouchAreas` polling (700 ms), `parseAreas`.
  - protocol: `touchAreas.show`, `touchAreas/list`.
  - extension: overlay layer and the list ("W × H", "touch area W × H" when grown).
  - test: `runtime-js/test/overlays.test.ts` (`touchAreas`, `grow`, `gestureKinds`) stays; e2e on both platforms
    checks the tab bar buttons are listed.
- [ ] **Open a touch area's code**.
  - core: `location(area)` through `InspectorService.location`.
  - protocol: `touchAreas.open`.
  - extension: double-click → `showTextDocument`; no location → status message.
  - test: e2e.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`overlay/AnimationService.kt`,
  `settings/DeviceSettingsService.kt`)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [foundations/webview-ui.md](../foundations/webview-ui.md),
  [foundations/settings.md](../foundations/settings.md)
- [run-debug/device.md](../run-debug/device.md) (overlay), [run-debug/run.md](../run-debug/run.md) (reload),
  [run-debug/device-settings.md](../run-debug/device-settings.md)
- [element-inspector.md](element-inspector.md) (source locations)

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. On a screen with a Reanimated animation (dev lab), choose 0.25×: it runs four times slower.
2. Pause, Next Frame, +10 Frames: the animation moves by one and by ten frames.
3. On Android with the checkbox on, a screen transition is slowed too; Normal puts the scale back to 1.
4. Reload JS while at 0.25×: the speed is applied again.
5. Show touch areas: buttons and tab bar items are outlined, `hitSlop` areas dashed; double-click one opens its
   JSX.

## Gaps, risks, open questions

- The worklet clock depends on Reanimated internals (`runOnUISync`, `executeOnUIRuntimeSync`); unchanged from
  JetBrains, but a Reanimated upgrade can break both IDEs at once.
- If VS Code closes while the Android animation scale is slowed, the emulator keeps it; the daemon should reset
  it on shutdown (JetBrains has the same gap).
