# Third-party notices

## facebook/idb — MIT License

`sim-helper` contains code derived from [facebook/idb](https://github.com/facebook/idb)
(FBSimulatorControl): simulator framebuffer discovery, the DTUHID message formats, the simulator XPC
bridging and the Purple orientation event. Copyright (c) Meta Platforms, Inc. and affiliates. The full
license text ships with the helper as `bin/sim-helper-NOTICES.txt` (see `sim-helper/THIRD_PARTY_NOTICES`).

## Android Emulator gRPC API — Apache License 2.0

`plugin/src/main/proto/emulator_controller.proto` is copied from the Android SDK emulator.
Copyright (C) 2018 The Android Open Source Project. Licensed under the Apache License, Version 2.0.

## gitleaks rules — MIT License

`plugin/src/main/resources/security/gitleaks-rules.json` is converted from the default rule set of
[gitleaks](https://github.com/gitleaks/gitleaks) v8.30.1 (`config/gitleaks.toml`) by
`plugin/scripts/gitleaks`. Copyright (c) 2019 Zachary Rice. The license text ships with the plugin as
`security/gitleaks-LICENSE.txt`. Only the rules are used; gitleaks itself is not bundled or run.

## Runtime dependencies provided by the IDE

gRPC (Apache 2.0), Protocol Buffers (BSD-3-Clause) and kotlinx.serialization (Apache 2.0) are used from
the IDE at runtime and are not bundled.

## Not bundled, used when present

- Apple's CoreSimulator and SimulatorKit frameworks are loaded at runtime from the user's Xcode; they are
  not redistributed.
- `runtime-js` and `packages/preview` have no third-party runtime dependencies.
- `android-helper` (the TalkBack-order reader pushed to emulators) uses only the Android SDK's
  `android.jar` to compile; nothing from it is bundled.
- Tools started on demand from the user's project or npm: Expo CLI, EAS CLI (`eas-cli`), Expo Doctor,
  the Maestro CLI, `adb`, `xcrun simctl` and `devicectl`. They are not shipped with the plugin.
