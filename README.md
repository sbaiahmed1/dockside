# Dockside

A React Native and Expo workspace for WebStorm and IntelliJ IDEA. The iOS Simulator and the Android emulator
run inside the IDE, next to your code, with the tools you would otherwise open in three other apps: run,
debug, inspect, profile and ship.

[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/36860-dockside) ·
[Website](https://sbaiahmed1.github.io/dockside/) ·
[`dockside-preview`](https://www.npmjs.com/package/dockside-preview) ·
[`dockside-mcp`](https://www.npmjs.com/package/dockside-mcp)

![The Dockside tool window: the device beside the timeline of the last 30 seconds](website/img/1-timeline.jpg)

## Install

1. In WebStorm, open **Settings | Plugins | Marketplace**, search for **Dockside** and install it.
2. Open your React Native or Expo project. The **Dockside** tool window appears on the right.
3. Pick a simulator or emulator in the device list, then click **Run**. Dockside starts Metro, builds the app
   if it has to, installs it and launches it.

### Requirements

- macOS, with Xcode for iOS and the Android SDK (with an AVD) for Android.
- WebStorm or IntelliJ IDEA 2026.3 or later.
- React Native 0.76+ or Expo SDK 52+.

Physical devices work too: Run, the logs and the inspectors all apply. An iPhone or iPad on a cable is shown
view-only (touch stays on the device), and macOS asks once for camera access because it treats the device's
screen as a camera. Windows and Linux are not supported.

## What it does

The device is on the left of the tool window and the tools are in tabs beside it, in four groups: what acts on
the screen, the app's data, its output, and shipping.

### Run and debug

| | |
|---|---|
| **Device** | An interactive simulator or emulator: touch, keyboard, rotation, hardware buttons. Two devices at once, with taps mirrored. |
| **Run** | Metro, the native build, install and launch in one click. Native builds are skipped when the `@expo/fingerprint` hash has not changed. |
| **Flavours** | Environments from `app.config.ts`, package.json scripts, `.env.<name>` files or eas.json profiles, in a picker beside the device list, each with its own build cache. |
| **Debugger** | WebStorm's JavaScript debugger attaches by itself: breakpoints in the editor, stepping, variables. |
| **Logs** | The JS console and uncaught errors with links to the source; native logs, Metro and build output in their own tabs. |
| **Network** | `fetch`, XHR and WebSocket traffic. Throttle, mock or fail requests; edit one and send it again from the app; copy as cURL. |
| **Crashes** | Native crashes with the crashing thread; frames in your project link to the code. |
| **Router** | The current route and the route list (Expo Router or React Navigation), navigate by path or deep link. |
| **Device settings** | Appearance, text size, contrast, locale, location, clean status bar, permissions, Face ID / fingerprint, clipboard. |

### Inspect

| | |
|---|---|
| **Element inspector** | Point at an element to open its JSX line; right-click for the component hierarchy. |
| **Styles** | Edit styles live and write them back to the source; the box model; a layout overlay with margins, padding and gaps. |
| **Component previews** | `preview(<Component />)` from `dockside-preview`: a ▶ gutter icon shows the component alone on the device, with a form for its props and visual snapshots. |
| **Accessibility** | Audits against EN 301 549 / WCAG: labels, contrast, touch targets, text size, screen reader order. Fixes in the editor, and JSON, JUnit and HTML reports for CI. |
| **Design overlay** | An image, a clipboard picture or a Figma frame over the device, semi-transparent or as the difference. |
| **Animations** | Reanimated at ½×, ¼×, ⅒×, paused or frame by frame; the touch areas of gestures and touchables. |

### Understand what happened

| | |
|---|---|
| **Timeline** | The last 30 seconds on one time axis (touches, routes, logs, requests, state, slow frames, errors) under the screen replay. |
| **Bug report** | A capture exported as one HTML file, with the replay and every event, to send to someone. |
| **CPU profiler** | A flame graph of the JS thread; your code, React and libraries have their own colours; double-click a bar to open its source. |
| **Performance** | Frame rate, slow commits and why components rendered, re-render outlines on the device, memory leaks from heap snapshots, startup time. |
| **State and storage** | Zustand, Redux, Jotai and React Query with time travel; Async Storage, MMKV, SecureStore and SQLite. |
| **App tab** | Your app's own commands and data panels, registered from its code with `command()` and `panel()`. |
| **Recording** | Screenshots, screen recordings, and "save replay" of the last 30 seconds as MP4. |

### Ship

| | |
|---|---|
| **Store checks** | The iOS privacy manifest, permission texts, icons, launch screens, versions, target SDK, release signing, unused Android permissions. |
| **Security checks** | Secrets in the production bundle, traced to their source line; tokens in storage; plain-HTTP settings and requests. |
| **App size** | An APK, AAB, IPA or .xcarchive by category, with what changed since the last build; the JS bundle by package. |
| **Translations** | Translation files side by side: missing and untranslated values, differing placeholders, unused keys. Language switch and pseudo-localization. |
| **Screen tour** | Every Expo Router route in light and dark mode, kept as a baseline to show which screens changed later. |
| **Expo and EAS** | Expo Doctor and upgrades, EAS builds and updates, push notifications and deep links, the New Architecture status of the app and its libraries. |

## AI agents

[`dockside-mcp`](packages/mcp) gives Claude and other agents 50 tools on the running app: see and drive the
device, run the app, read logs and network traffic, inspect components, state and storage, audit accessibility.
**Tools | Connect Claude to Dockside…** sets it up, or by hand:

```sh
claude mcp add --scope user dockside -- npx -y dockside-mcp
```

## Privacy

Dockside has no telemetry. Everything stays on your machine, except the requests the upgrade assistant makes
for public package information (npm, unpkg, GitHub) and the Figma API when you load a frame yourself.

## Development

### Repository

```
plugin/            Kotlin plugin (IntelliJ Platform Gradle Plugin 2.x)
sim-helper/        Swift package: iOS streaming, input and video encoding
android-helper/    Java helper run on the Android device for the accessibility tree
runtime-js/        TypeScript injected into the app over the DevTools protocol
packages/preview/  npm package dockside-preview
packages/mcp/      npm package dockside-mcp
examples/expo-app/ Expo app used for manual and automated testing
website/           The landing page
```

### How it works

- **iOS**: a bundled Swift helper reads the simulator's framebuffer through CoreSimulator and sends touch,
  keys, buttons and rotation.
- **Android**: the emulator's own gRPC API, for frames, multi-touch, keys and rotation.
- **The app**: no Metro or Babel patching. The plugin talks to the app over the DevTools protocol through
  Metro's inspector proxy, injects `runtime-js`, and shares its single connection with the IDE's debugger
  through a local proxy.

### Build and run

Needs JDK 17+ to run Gradle (JDK 25 is provisioned for compilation) and Node.js for the runtime bundle.

```bash
./gradlew :plugin:runIde          # sandbox WebStorm with the plugin, opening examples/expo-app
./gradlew :plugin:buildPlugin     # plugin/build/distributions/dockside-<version>.zip
./gradlew :plugin:verifyPlugin    # JetBrains Plugin Verifier
```

`localIdePath` in your own `~/.gradle/gradle.properties` points at an installed IDE; without it WebStorm is
downloaded.

### Tests

```bash
./gradlew :plugin:test                                   # unit tests
(cd runtime-js && npm test)                              # injected runtime
(cd sim-helper && swift test)                            # helper
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=ios DOCKSIDE_TEST_DEVICE=<udid> ./gradlew :plugin:test
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=android ./gradlew :plugin:test
```

The device tests boot devices, build and launch `examples/expo-app`, and exercise every feature against the
running app.

### Releasing

The plugin: [docs/release.md](docs/release.md). The npm packages: [packages/README.md](packages/README.md).

## Licence

MIT, see [LICENSE](LICENSE). [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) lists the included third-party
code.
