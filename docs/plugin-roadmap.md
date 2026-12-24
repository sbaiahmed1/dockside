# Plugin roadmap (beyond accessibility)

Items are checked off when built and verified on the iOS simulator and the Android emulator (or, where
a platform cannot do it, on the one that can, with the reason noted).

## 1. Performance

- [x] **Performance monitor**: live JS frame rate, UI frame rate, JS thread load and memory, graphed next to
      the device; dropped frames marked with what was rendering then.
      Tool window → Performance: JS frames/s, longest JS frame, Hermes heap, slow commits (> 16 ms) with their
      slowest components (double-click opens the code); app process CPU and memory (iOS: ps on the simulator's process;
      Android: /proc); Android also UI frames/s and janky frames (gfxinfo). Verified: PerfLab's 120 ms SlowList shows as
      ~120 ms stalls and slow commits naming SlowList on both platforms.
- [x] **React profiler**: record a session; slowest commits, slowest components and why each re-rendered
      (props, state, hooks, context, parent), each linked to its source.
      Performance tab → Profile Renders / Stop Profiling → Renders: each component's renders, time and reasons (mount,
      `props: <name>`, `props: <name> (new object, same value)`, `hook <n>`, context, parent); double-click opens it.
      Verified on ProfileLab on both platforms: Counter for its count, Label for a re-made style object, Clock for its
      state hook, the memoized Footer not at all.
- [x] **Memory leaks**: Hermes heap snapshots before and after a navigation; what grew, by constructor, and
      which component holds it.
      Performance tab → Take Heap Baseline / Compare Heap → Memory: objects created since the baseline and still alive,
      by constructor, with the chain of references that holds them and the function that keeps them (Hermes closure
      locations, symbolicated; double-click opens it). Hermes numbers scope variables instead of naming them, so the
      chain shows slots (Environment.27). Verified: LeakLab's 3 mounts leave exactly 1500 LeakedItem objects, kept by the
      listener at dev-lab.tsx:93, on both platforms.
- [x] **Bundle analysis**: the Metro bundle broken down by package and file (treemap), heavy dependencies
      flagged with lighter alternatives.
      Tool window → Bundle → Analyze Bundle: Metro builds the production bundle of the running app (same entry, platform
      and transform options; minified, dev=false) and its index source map; bytes per file and package, a treemap, known
      heavy packages with alternatives, duplicate installs. Verified: 2.4 MB (iOS) / 2.5 MB (Android) for the example
      app, react-native-reanimated the largest package (~625 KB), the lab files under (app).
- [x] **Startup time**: time from launch to the first screen and to an interactive app, per run, with history
      to spot regressions.
      Performance tab → Startup: each launch from Dockside, split into native start (launch command → React Native starts),
      runtime and bundle load, and app code to the first screen (React Native's rnStartupTiming marks, turned into wall-clock
      time), compared with the median of the five launches before on the same device (⚠ when 20% slower). React Native's
      "startup finished" mark stands for interactive: Dockside's runtime arrives after it. Verified on both platforms.

## 2. State and data

- [x] **Storage inspector**: AsyncStorage, MMKV, SecureStore and SQLite on the device: view, edit, delete.
      Tool window → Storage: Async Storage, MMKV (default and other stores, found from their files), SecureStore (no key
      listing exists: keys the app used, or looked up by name) and expo-sqlite databases (with a SQL box), through the app's
      own modules; edits and deletes. Verified with StorageLab on both platforms (after a native rebuild through Dockside).
- [x] **State inspector**: Redux, Zustand, Jotai and React Query stores, with an action history and time travel.
      Tool window → State: stores found among the app's module exports and providers (Zustand, Redux, Jotai atoms, React
      Query clients), each change recorded (actions, setState, atom sets, query cache events), Jump to State for Zustand,
      Jotai and Redux (Redux after a JS reload: the store is then made through Dockside's Redux DevTools hook), Refetch /
      Invalidate for queries. Verified with StateLab on both platforms.
      Laid out like Redux DevTools: the store in a picker; the action log with how many values each changed (thunks and
      no-change actions greyed, a filter); Diff (paths, old → new; double-click shows it in the state), Action (payload)
      and State as a foldable JSON tree in the editor's colours, folds kept from one action to the next. The runtime
      records each change's diff (identity first, so only what changed is walked) and sends a full state only for the
      selected action, always valid JSON (cycles, functions, long lists cut). Network uses the same tree: Headers as
      foldable sections (General, query parameters, response and request headers), Payload and Response as a JSON tree
      or form fields with a highlighted Raw view, status colours, a waterfall column and timing bars. Verified on the
      iPad simulator against StateLab and a local server (JSON, JSON POST, form POST, 404 HTML), with rendered images.
      Storage too: values summed up in the table and shown on the right as the same tree (Raw view, copy), JSON kept
      inside strings decoded (redux-persist's slices, marked "JSON string"), edited in a JSON editor that checks the
      JSON and saves it back compact when it was stored compact. SQLite: a list of tables (a click shows the first 100
      rows), NULL greyed, numbers to the right, and the selected row as fields with JSON cells unfolding. Verified on
      the iPad simulator with StorageLab, a redux-persist value and a table with a JSON column.
- [x] **Live style editing**: change the selected element's styles in the inspector, see it on the device,
      write the change back to the code.
      Tool window → Styles: the element picked with Inspect Element (or selected in Components); edit a value or add one, it
      changes on the device at once (overrideProps on its native view); Write to Code edits the JSX that creates it (inline
      style object, StyleSheet.create entry, style array, or a new style). Verified on both platforms: the card's height
      changes on the device, then `styles.card` and the title's inline style are rewritten.

## 3. Network

- [x] **Throttling and offline**: slow 3G, offline and packet loss (Android emulator network settings; JS-level
      throttling where the platform has none).
      Network tab: profiles (Fast 4G … EDGE, Offline) and packet loss. While set, the app's fetch (Expo's native fetch included)
      and XMLHttpRequest requests go through a proxy in the IDE (Android: adb reverse), which delays, limits and drops them;
      the bundler is left out. Native image loads are not affected. Verified: Slow 3G 60 KB in ~1.6 s, offline and 100% loss
      fail, on both platforms.
- [x] **Mocking**: override a response, delay it, or pause a request at a breakpoint from the Network tab.
      Network tab → Mocks & Breakpoints: rules by URL text (and method) to answer (status, body, type, delay), fail, or hold
      a request until Continue / Fail in the tab. Verified on both platforms with fetch and XMLHttpRequest.

## 4. Previews and visual testing

- [x] **Preview matrix**: a component at once in several sizes, light and dark, and large text.
      Previews tab → Preview Matrix: the preview captured in light, dark, at the largest text size, laid out 320 pt wide and in
      landscape (settings put back), side by side. Verified on both platforms (ThemeCard: dark is dark, large text and
      narrow differ; landscape shows its text under the Dynamic Island, a real find).
- [x] **Preview controls**: edit a preview's props from a form, without touching the code.
      Previews tab: the selected preview's props as a form (text, numbers, switches, JSON); Enter applies the value on the
      device (dockside-preview merges it over the element's props). Verified: ThemeCard's title and count changed and put back.
- [x] **Visual regression**: screenshots of every preview saved as a baseline; after a change, the previews
      that differ, with the changed pixels shown.
      Previews tab → Save Baseline Pictures (.dockside/previews/<platform>/) / Compare with Baseline: each preview captured again,
      changed pixels counted and shown in red (status bar left out). Verified: no change, then ~10% after a colour edit to
      ThemeCard and none for StyleLab, on both platforms.

## 5. Testing

- [x] **Record a test**: record taps and typing on the device panel, save as a Maestro flow, run it from the IDE.
      Device toolbar → Record Test: taps (by test id or text when the app can tell, else by position), long presses, swipes,
      typing and Back become a Maestro flow in .maestro/; Run Test… plays a flow through Dockside's input (Maestro itself is not
      installed here; its CLI runs the same files). Verified with FormLab on both platforms. Fixed on the way: iOS typing
      used US key codes, so on a French (AZERTY) Mac "Ada" came out "Qdq"; the helper now types with the
      layout of the Mac's language, which it sets on the simulator before an app starts (an app keeps the one it started with).

## 6. Project health

- [x] **Project health**: `expo-doctor`, dependency versions checked against the SDK, config plugins validated;
      Alt+Enter fixes in package.json / app.json.
      Inspection "Expo project health" (package.json, app.json; offline): ranges that exclude the version the installed SDK
      expects (expo/bundledNativeModules.json), installed versions that do not match, config plugins not installed, and
      packages whose plugin sets permissions missing from "plugins"; fixes change the version, remove or add the plugin.
      Tools → Run Expo Doctor runs npx expo-doctor. Verified with a fake broken project (fixes applied) and on the example app
      (no issues; expo-doctor 20/20). A project check: no device involved.
- [x] **Upgrade assistant**: React Native / Expo upgrades with a guided diff of what changes.
      Tools → Upgrade Expo / React Native…: newer Expo SDKs (npm dist-tags) or React Native, the package.json changes from the
      target SDK's expected versions shown in a diff, release notes, React Native's template diff (rn-diff-purge) when the
      native folders are kept by hand; Apply writes package.json (only version strings) and runs npm install and
      expo install --fix. Verified against the real registries (SDK 57 → 58 plan; 0.76 → 0.77 template diff). The example
      app is on the newest SDK (58.0.26), so it was not upgraded.
- [x] **EAS**: start builds and OTA updates from the IDE, with their status in a tool window (needs an Expo
      account to run against the service).
      Tool window → EAS: account, builds (double-click downloads a finished one), updates; Start Build… (platform, eas.json
      profile) and Publish Update… (branch, message), through the EAS CLI's JSON output. Verified here: parsing, eas.json profiles,
      and the not-logged-in path with the real CLI. **Not run against EAS**: this Mac is not logged in to Expo and the example
      app is not linked to an EAS project (`npx eas-cli login`, `npx eas-cli init`).

## 7. Devices

- [x] **Push notifications and deep links**: compose and send them to the simulator / emulator, with saved presets.
      Tool window → Push & Links: notifications (title, body, JSON data) and links, kept as presets (a link to the app's
      scheme to start with). iOS: a real APNs payload (simctl push). Android emulators cannot get pushes without Firebase: the
      notification is delivered in the app through expo-notifications, so its received handlers run (a system notification
      without it). Verified on both platforms: NotifyLab received "Order shipped #42"; expoapp://explore opened the Explore tab.
- [x] **Physical devices**: USB Android phones and iPhones (needs a connected device to verify).
      Android phones (adb devices that are not emulators) get an adb session: the screen as H.264 video from the phone's
      hardware encoder (`screenrecord`, decoded by the helper with VideoToolbox; PNG screencaps only as a fallback, which
      cost a busy phone about 80% of a core each and showed under one frame a second), captured once per phone however
      many projects show it; input through one `adb shell` kept open, a tap as `input tap`, a drag sent as it moves
      (`input motionevent`, Android 11+); Run App uses their serial. Paired iPhones and iPads are listed through devicectl; Run App builds for them
      (signing with your team), installs and launches with devicectl, pointed at this Mac's network address (Metro then
      serves on the LAN). Their screen is shown view-only when connected with a cable: the helper streams the screen-capture device macOS offers (as QuickTime Player does), signed with the camera entitlement; taps stay on the device. Verified: an iPad mini on iPadOS 26 shown live in the panel (its capture ID is not its UDID, so it is found by name). Verified: the phone path on the emulator (frames, typing and taps
      into FormLab), and this Mac's paired iPhone and iPad listed. **Not verified**: no Android phone connected; the app was
      not installed on the iPhone/iPad (needs signing and the owner's go-ahead).
- [x] **Two devices at once**: iOS and Android side by side, taps mirrored to both.
      Device toolbar → Mirror to Another Device: a second device shown beside the first. Taps are repeated on the same element there
      (found by the tapped element's label in its accessibility tree, since iOS and Android lay out differently), at the same
      place otherwise; swipes, typing and buttons are repeated as they are. Verified both ways (iOS → Android and Android → iOS):
      one tap on "click me" counted on both devices.

## 8. Localization

- [x] **Language switch and pseudo-localization**: switch the app's language, find untranslated strings, and
      stretch strings (pseudo-locale) to catch truncation, reusing the layout checks.
      New Localization tab. Switch Language sets the app's own language (iOS app defaults, Android per-app locales) and
      restarts the app; System Language puts it back. Find Untranslated Text compares the screen in another language with
      now and lists the texts that stay the same. Check Layout (Pseudo) makes every text accented and 40% longer and runs
      the accessibility audit's cut-off/overlap checks; a checkbox leaves pseudo text on to look at. Inspection "Text not
      translated" flags literal <Text> strings in apps that use an i18n library. Verified on iOS and Android with LocaleLab:
      "Settings" and "Continue" found untranslated, the greeting translated, "Continue" cut off with longer text, the
      language restored afterwards.

## 9. Shipping the plugin

- [ ] **Marketplace release**: Plugin Verifier, plugin signing, signed and notarized simulator helper,
      third-party notices, final name (notarization needs an Apple Developer ID).

      Done here (see docs/release.md): Plugin Verifier "Compatible" against WebStorm 2026.3. Fixed a missing
      dependency on the XML plugin, which would have crashed the JSX inspections in IDEs without it. Replaced
      the internal ModernApplicationStarter (CLI audit, rechecked: wrong arguments → usage, exit 2) and the
      deprecated openFile. The iOS helper is now signed with the hardened runtime (ad hoc by default; Developer
      ID from DOCKSIDE_SIGN_IDENTITY), and an iOS device test passed with it. Added a notarizeSimHelper task,
      Marketplace signing and publishing from environment variables (beta channel from the version), the
      Marketplace description, change notes, the plugin icon and updated notices.
      Waiting for you: a Developer ID Application certificate (only Apple Development is installed, which
      cannot be notarized), a plugin signing certificate and Marketplace token, and the final name and vendor.