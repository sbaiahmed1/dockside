# Dockside

A JetBrains IDE plugin (WebStorm / IntelliJ IDEA 2026.3+) for React Native and Expo development: a live,
interactive iOS Simulator and Android emulator inside the IDE, one-click run, and tools that talk to the
running JavaScript. "Dockside" is a working name.

## Layout

Everything is in one **Dockside** tool window on the right side: the device on the left of the window, the
tools in tabs beside it (Styles, Components, Accessibility, Previews, Design, Animations, Logs, Crashes, Network, Performance,
Bundle, Storage, State, EAS, Push & Links, Localization, New Arch, Release, Native Logs, Metro, Build). Drag the divider between them
to give the device more or less room. Styles → Pick on Device turns on Inspect Element.

## Features

| Feature | How it works |
|---|---|
| Device preview | iOS: bundled Swift helper reads the simulator framebuffer (CoreSimulator) and sends touch, keys, buttons and rotation (DTUHID / Purple events). Android: the emulator's gRPC API (frames, multi-touch, keys, rotation). |
| Run app | Starts Metro (Expo CLI or React Native CLI), builds with `expo run` / `react-native run-*` / custom commands, skips native builds when the `@expo/fingerprint` hash is unchanged, installs and launches. |
| Logs | JS console and uncaught errors over the DevTools protocol, symbolicated through Metro, with links to source. Native logs (unified log / logcat) in a separate tab. |
| Debugger | WebStorm's JavaScript debugger attached automatically through a local DevTools proxy that shares the plugin's single connection to the app. |
| Element inspector | Hover to highlight, click to open the JSX line (`_debugStack` symbolicated through Metro), right-click for the component hierarchy. |
| Network inspector | `fetch` / XHR / WebSocket captured in JavaScript (works with Expo's native fetch), plus DevTools `Network` events for native loads. |
| Re-render outlines | React commit hook; changed components are outlined over the device image with render counts. |
| Router | Current route and route list (Expo Router file routes or React Navigation state), navigate by path or deep link, back. |
| Component previews | `preview(<Component />)` from the `dockside-preview` package; ▶ gutter icon shows it alone on the device. |
| Device settings | Appearance, text size, contrast, locale, location, clean status bar, permissions, Face ID / fingerprint, clipboard, open URL. |
| Recording | Screenshots, screen recording and "save replay" (last 30 seconds) as H.264 MP4, encoded by the helper (AVFoundation). |
| Screen tour | Visits every Expo Router route in light and dark mode with animations off, keeps the pictures as a baseline and shows which screens changed later. |
| Crashes | The app's native crashes on the device (iOS crash reports, Android dropbox), with the crashing thread; frames in the project link to the code; a notification when the app crashes. |
| Layout overlay | Show Layout outlines every view and draws the chosen element's margin, border, padding and gaps over the device; the Styles tab shows its box model. |
| Design overlay | A design (image, clipboard picture, Figma frame) over the device, per screen, semi-transparent or as the difference. |
| Animations | Reanimated's animations at ½×, ¼×, ⅒×, paused, or one frame at a time (Android's native animations follow); touch areas of Gesture Handler and touchables, with hitSlop. |
| New Architecture | What the app runs (Fabric, TurboModules, bridgeless), the project's settings, libraries that only run through the interop layer, old-architecture APIs in the code. |
| Store checks | Release tab: the iOS privacy manifest (APIs that need a reason, found in the linked native code), permission texts that are missing, generic or never used, icons, launch screens, versions, target SDK, release signing, Android permissions no linked code uses. |
| Security checks | Release tab: secrets in the production bundle (traced to their source line), the app's code and public .env values, found with Dockside's own patterns plus gitleaks' rules for about 200 providers (`plugin/scripts/gitleaks` updates them); tokens in Async Storage or MMKV; plain-HTTP settings and requests. |
| App size | Release tab: an APK, AAB, IPA, .app or .xcarchive by category (code, native libraries per ABI, frameworks, JavaScript bundle, assets), compressed and uncompressed, with what changed since the last build. |
| Flavours | Environments declared in `app.config.ts` (`process.env.APP_ENV` with `int` / `qua` / `prd`…), package.json scripts, `.env.<name>` files or eas.json profiles: a picker beside the device list; Run App sets the flavour's variables for the app config, prebuild (`--clean` when the flavour changes), the build and Metro, with a build cache per flavour. Development builds (expo-dev-client) open straight on Dockside's bundler. |
| Translations | Localization tab: the app's translation files side by side (JSON catalogs such as i18next, catalogs written in TypeScript as one object per language, iOS `.strings`, Android `strings.xml`); missing, empty and untranslated values, placeholders that differ, unused keys; edit a value in place; the keys of the texts on the screen. |
| AI / MCP | 23 `rn_*` tools contributed to the IDE's MCP server: screenshot, tap, swipe, type, logs, network, inspect, route, navigate, run (with a flavour), flavours, reload, evaluate JS, audits, release checks, translations, app size. |

## Repository layout

```
plugin/        Kotlin plugin (IntelliJ Platform Gradle Plugin 2.x)
sim-helper/    Swift package: dockside-sim-helper (iOS streaming/input, video encoding)
runtime-js/    TypeScript injected into the app over the DevTools protocol (bundled into the plugin)
packages/preview/  npm package `dockside-preview`
examples/expo-app/ Expo SDK 58 app used for manual and automated testing
```

## Requirements

macOS with Xcode (iOS) and/or the Android SDK with an AVD (Android); JDK 17+ to run Gradle (JDK 25 is
provisioned for compilation); Node.js for the runtime bundle.

## Build and run

```bash
./gradlew :plugin:runIde          # sandbox WebStorm with the plugin, opening examples/expo-app
./gradlew :plugin:buildPlugin     # plugin/build/distributions/dockside-<version>.zip
./gradlew :plugin:verifyPlugin    # JetBrains Plugin Verifier
```

`localIdePath` in your own `~/.gradle/gradle.properties` points at an installed IDE; without it WebStorm is downloaded.

## Tests

```bash
./gradlew :plugin:test                                   # unit tests
(cd runtime-js && npm test)                              # injected runtime
(cd sim-helper && swift test)                            # helper
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=ios DOCKSIDE_TEST_DEVICE=<udid> ./gradlew :plugin:test
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=android ./gradlew :plugin:test
```

The device tests boot devices, build and launch `examples/expo-app`, and exercise every feature against
the running app.

## Before publishing

- The plugin is under the MIT licence (`LICENSE`).
- Sign and notarize `dockside-sim-helper` with a Developer ID (it is ad-hoc signed by local builds).
- Plugin signing (`CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`) and `PUBLISH_TOKEN` come from the
  environment; they are set as the repository's secrets. The first version is uploaded to the Marketplace by hand.
- Physical devices: Run App, logs and the inspectors work; an iPhone or iPad on a cable is shown view-only (input stays on
  the device); macOS asks once for camera access, since it treats the device's screen as a camera.
- Windows/Linux would need an Android-only build.

See `THIRD_PARTY_NOTICES.md` for included third-party code.
