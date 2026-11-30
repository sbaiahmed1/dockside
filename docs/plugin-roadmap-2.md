# Dockside roadmap, part 2

The second list of features, after `plugin-roadmap.md` (22 items) and `accessibility-roadmap.md`
(43 items). Each item is ticked once it works and has been checked on the iOS simulator and the Android
emulator, with a note on how.

**Done:** 2, 3, 4, 5, 6, 7, 14, 15, 16, 18 and 21.

## Biggest impact

- [ ] **1. Windows and Linux support (Android only).** The plugin needs macOS today.
- [x] **2. Screen tour.** Visit every route automatically and capture it in light and dark mode; the next
      run flags the screens that changed, with a picture of what changed.
      Previews tab → Screen Tour: Save Baseline / Screen Tour: Compare. Visits every Expo Router route (routes with
      parameters such as [id] are left out and listed) in light and dark mode, with animations off (Reduce Motion; Android
      animation scales 0) and the app reloaded so screens mount without them. Pictures are kept per device in
      .dockside/tour/<device>; two pictures a second apart mark anything still moving, which comparisons ignore. Results list
      each screen (changed share of pixels); double-click shows the changes in red. Navigation goes through Expo Router
      inside the app, not deep links (iOS asks "Open in…?" for those; the URL bar uses it too now). Routes no navigator
      shows are reported, not opened. Verified on the iPad simulator and the Android emulator with the example app: an
      unchanged tour differs by exactly 0%; editing /explore's title is caught (0.35% iOS, 1% Android) and / is not.
- [x] **3. Crash reports.** Collect native crashes from the device (iOS crash reports, Android crashes and
      tombstones), show the crashing thread, and link frames to the project's code.
      New Crashes tab: the app's crashes on the selected device, newest first: what (signal, exception, or the "Caused by"
      of a Java trace), why (exception message, abort message, or which process sent the signal), and the crashing thread.
      For an Objective-C exception (how a JS error ends a release build), the thread where it was thrown. Frames in the
      project's code are links. Copy Report copies the full text. iOS: crash reports on the Mac
      (~/Library/Logs/DiagnosticReports), filtered by bundle id and simulator. Android: the system's dropbox (Java crashes
      and native tombstones), filtered by package. When the app stops answering after a launch, a new crash raises a
      notification with "Show Crash". Verified: unit tests for both formats; on the iPad simulator a SIGSEGV sent to the
      app is listed ("sent by kill"); on the Android emulator `am crash` is listed (CrashedByAdbException, its frames).
- [x] **4. New Architecture readiness.** What the app runs (Fabric, TurboModules, bridgeless), the
      libraries without New Architecture support, and old-architecture APIs in the app's code.
      New Arch tab: what the running app uses (Fabric, TurboModules, bridgeless, React Native version, asked from the app);
      what the project sets (newArchEnabled in gradle.properties, Podfile.properties.json, app.json; React Native 0.82+
      has no old architecture, so it is always on); each dependency with native code: Expo module, codegen module, Nitro
      module, or old-architecture module that only runs through the interop layer; old-architecture APIs in the app's code
      (NativeModules, requireNativeComponent, UIManager view-manager calls, findNodeHandle, setNativeProps), click to
      open. Editor inspection "Old React Native architecture API" warns on those as you type. Everything is read
      locally; nothing is sent to an online directory. Verified: unit tests (made-up project with each kind of library,
      old settings, old APIs; the inspection in the editor); on the iPad simulator and the Android emulator the example
      app reports Fabric, TurboModules and bridgeless on React Native 0.88.1, and all 30 native libraries pass (21 Expo
      modules, 8 codegen, 1 Nitro).

## UI work

- [x] **5. Layout overlay.** Margins, padding and flex boxes drawn over the device.
      Device toolbar → Show Layout: a thin outline around every view on the screen, and for the element chosen in the
      Styles tab (or under the pointer in Inspect mode) its box model in the colors browsers use: margin (orange), border
      (yellow), padding (green), content (blue), the gaps between its children (purple), and a label with its component,
      size, direction and gap. It follows the app (scrolling, animations) while shown. The Styles tab shows the same box
      model as a diagram (margin, border, padding and content size). Sides come from the style (shorthands, axes, start/end,
      percentages of the parent's width; "auto" shown as such), sizes and positions from the device. Verified on the iPad
      simulator and the Android emulator with a lab row (margin 8, border 2, padding 16, row with gap 12): the sides match,
      the children measure 12 points apart and 18 in from the edge, and the painted picture has the padding green and the
      margin orange where they are on the device.
- [x] **6. Design overlay.** A Figma frame or an image laid semi-transparently over the device.
      New Design tab: choose an image, paste one from the clipboard (Figma's Copy as PNG), or import a Figma frame from its
      link (Figma's API, with a personal access token kept in the IDE's password storage; the token and file key go to
      Figma only). The design belongs to the screen shown (a route or a preview) or to every screen, is kept in
      .dockside/design, and comes back when that screen is shown again. Overlay with an opacity slider, or Difference (black
      where the app matches the design). Verified on the iPad simulator and the Android emulator: the screen itself as the
      design differs by exactly 0, a design with a changed band does not, another screen has no design, a design for every
      screen shows there; unit tests for Figma links (design, file, branch links), the API call against a local server
      (token header, node id, 403), and the difference picture.
- [x] **7. Animation inspector.** Slow motion and frame-by-frame stepping for Reanimated; touch areas for
      Gesture Handler.
      New Animations tab: speed 1×, ½×, ¼×, ⅒×, Pause, Next Frame and +10 Frames. The plugin wraps the two clocks of
      Reanimated's UI runtime (frame times and animation start times), so every worklet animation, layout animation and
      keyframe slows down, stops or moves on one frame (1/60 s) together; after a reload the chosen speed is put back. On
      Android the system's animation scales follow (screen transitions, native-driven Animated); on iOS native transitions
      keep their speed. The device's status line shows when animations are slowed or paused. Show Touch Areas (device
      toolbar or the tab): what answers touches — Gesture Handler detectors (v2 objects, v3 hooks, compositions, the old
      handler components) and React Native touchables — with the area grown by hitSlop dashed, disabled ones gray, and
      areas below the minimum size (44 pt iOS, 48 dp Android) orange; listed in the tab, double-click to open the code.
      Verified on the iPad simulator and the Android emulator with a lab spinner (withRepeat + withTiming): at ¼× the
      animation clock advances 510–520 ms in 2 s; paused, the spinner does not change and the clock stands still; 20 frames
      on moves the clock exactly 333 ms and turns the spinner; on Android the animation scale is 4 at ¼× and back to 1
      after; touch areas found: a pan with hitSlop 20 (40 points wider), a tap, and a 24-point button grown to 48 by
      hitSlop 12. Limitation: Reanimated 4's CSS animations run in native code and keep their speed. On an iPad running the
      app in a window (not full screen), the overlays are offset as the inspector's highlight is: the app does not know
      where its window is on the screen.

## Device simulation

- [ ] **8. GPS routes.** Play back a GPX file or a route drawn on a map.
- [ ] **9. Fake camera input.** Send an image or a QR code to the camera.
- [ ] **10. Sensors.** Accelerometer, battery level, low-power mode.

## Network and data

- [ ] **11. GraphQL view.** Operations by name, with variables and errors.
- [ ] **12. WebSocket and HAR.** Individual WebSocket messages; HAR export and import.
- [ ] **13. Mock server from OpenAPI.** Responses generated from the API spec.

## Release readiness

- [x] **14. Store checks.** iOS privacy manifest, permission texts, icons and splash screen, version
      numbers, permissions the app never uses.
      New Release tab → Store Checks, read from the project (nothing is sent anywhere). The native code the app links is
      listed library by library (Podfile.lock's pods, React Native's autolinking output, Expo modules, the app's own
      folders) and searched for the APIs Apple and Google look for when a build is submitted. Privacy manifest: each
      required-reason API category used (user defaults, file timestamps, boot time, disk space, keyboards), by which
      library and where, and whether the app's manifest or the library's own declares a reason (ITMS-91053). Permission
      texts: missing for an API the code uses (ITMS-90683), generic (Expo's "Allow … to access your …" defaults), or there
      but never used. Icons (1024 App Store icon: size, transparency; Icon Composer icons; Android adaptive icon and its
      monochrome layer), launch screens, versions (formats, Info.plist against MARKETING_VERSION, iOS against Android,
      app.json against the native projects, EAS remote versions), iPad orientations, export compliance, template bundle
      ids and packages, target SDK (Google Play asks for 36 since 31 August 2026), release builds signed with the debug
      key, and Android permissions: declared but no linked library declares or uses them, added by a library, needing a
      Play Console declaration, SYSTEM_ALERT_WINDOW in release builds, WRITE_EXTERNAL_STORAGE past API 29. Each finding
      opens its file at the line. MCP tool `rn_release_checks`. Verified: unit tests on made-up projects (each finding,
      comments and headers not counted, a library's own privacy manifest, tools:node="remove"); on the example app (run
      on the iPad simulator and the Android emulator) it finds the camera text and the Android CAMERA permission that no
      library uses, expo-location's motion and background-location texts left at Expo's generic default, Info.plist's
      1.0.0 against the target's 1.0, SYSTEM_ALERT_WINDOW in release, the debug-key release signing, and passes the
      privacy manifest (async-storage and MMKV read file timestamps, expo-device the boot time, both declared).
- [x] **15. Security checks.** Secrets in the JS bundle, tokens in Async Storage, plain-HTTP traffic.
      Release tab → Security. Secrets (AWS, Stripe secret, GitHub, Slack, OpenAI, Anthropic, SendGrid keys, private keys,
      Supabase service-role tokens, hard-coded passwords; Google API keys as a warning, to restrict) in the production
      bundle Metro builds for the running app, traced through its source map to the file and line (in a library: a
      warning), in the app's code, and in .env values that ship (EXPO_PUBLIC_, every value with react-native-config).
      Values are shown shortened, never whole. Tokens in plain storage: JWTs, values named like credentials and long
      random values in Async Storage and MMKV (SecureStore is where they belong); Android backups. Plain HTTP: what App
      Transport Security and Android's cleartext settings (manifest, network security config) allow in release builds,
      http:// in the app's code, and requests the app made without TLS (the bundler left out). MCP tool
      `rn_release_checks` (kind security). Verified on the iPad simulator and the Android emulator with the example app: a
      lab key (AWS's documentation example) is found in the production bundle at dev-lab.tsx:305, a JWT written to Async
      Storage is reported, a request to http://plain-http.dockside.test is listed, the bundler's requests are not, and the
      ATS and cleartext settings pass (local networking and plain HTTP in debug builds only).
- [x] **16. Native app size.** Breakdown of the IPA and the APK or AAB.
      Release tab → App Size: an APK, AAB, IPA, .app or .xcarchive (chosen, or from Recent Builds: Gradle's outputs,
      Xcode's products and archives for the project), by category — executable, frameworks, native libraries per ABI, dex
      code, JavaScript bundle, asset catalog, assets, resources, resource bundles, localizations, signature — each with its
      largest files, compressed (about the download) and uncompressed (about the install). Folders are measured by
      deflating each file as a ZIP would. Facts: version, minimum iOS, platform, architectures, ABIs, Hermes bytecode or
      plain JavaScript. For an AAB, about what Google Play sends one arm64 phone. Notes: development and simulator builds,
      several ABIs in an APK (and what an AAB saves), images over 300 KB. Each report is kept in .dockside/size, so the next
      shows what grew. MCP tool `rn_app_size`. Verified: unit tests (APK, AAB, IPA, .app); on the example app's builds, the
      development APK and simulator app each device runs, release builds made for the check (APK and AAB for arm64 and
      x86_64, a Release simulator app and an IPA of it): Hermes bytecode found in each release bundle; the AAB's download
      for an arm64 phone is 20.5 MB against 70.5 MB for the two-ABI APK; the .app's deflated estimate (40.5 MB) matches its
      IPA's ZIP size.
- [ ] **17. Store screenshots.** Every App Store and Play Store size, with device frames.

## Team and testing

- [x] **18. Translation editor.** Missing keys across languages; translation files side by side.
      Localization tab → Translations: the app's catalogs, found without running it — JSON files named by language
      (locales/fr.json, locales/fr/common.json: i18next, react-intl, i18n-js…), objects keyed by language in TypeScript or
      JavaScript ({ en: {…}, fr: {…} }, e.g. a typed defineStrings catalog; values that are functions are shown and edited as
      code), iOS .lproj/*.strings and Android values-*/strings.xml (translatable="false" respected). One row per key, one
      column per language, source language first. Marked: missing, empty, not in the source language, placeholders that
      differ from the source ({{name}}, {name}, ICU, %1$s, %@), and, as a hint, values left as in the source (acronyms
      and names the same in every language are not). Unused keys: no string literal or property in the code refers to
      them; keys built from a template (`status.${s}`, `${kind}Line${n}`) count as used. Filters (keys to fix, missing,
      empty, same as the source, placeholders, unused, on the screen) and search across catalogs. A value is edited in
      place: the change goes into the editor's document (one undoable change, saved, so Fast Refresh shows it), keeps
      the file's indentation, quotes and trailing commas, and a missing key is added after the key before it in the
      source language (nested objects created as needed). Texts on Screen: the keys of the texts the device shows now
      (placeholders match any text), and the texts found in no catalog (written in the code). MCP tool `rn_translations`
      lists the problems and writes a value. Verified: unit tests for each format (reading, checks, usage, edits);
      on a real app with 50 catalogs in TypeScript (4 languages, 1,658 keys each) read in 0.6 s, the catalogs that are
      only functions included, keys built at run time counted as used; on the iPad simulator and the Android emulator
      with the example app's catalog (src/lab/i18n, problems on purpose) and its TranslationLab preview: the problems
      found, the screen's four keys matched and its hard-coded text reported, the missing French value written with the
      file's formatting and the file restored.
- [ ] **19. Detox support.** Record and run Detox tests, as for Maestro.
- [ ] **20. Shareable bug reports.** One file with the replay video, logs, network calls and device
      information.
- [x] **21. Flavours.** Apps built in several environments (int / qua / prd) from one config.
      Found where projects declare them: app.config.ts / .js reading `process.env.X` (switch/case, ===, a union type,
      `?? 'prd'` as the default), package.json scripts that set the variable before an expo / react-native / eas
      command (cross-env too), `.env.<name>` files in the root and fastlane/, eas.json build profiles (profiles with
      their own env when no variable is switched). A picker beside the device list (hidden without flavours); Run App
      passes the flavour's variables to `expo config` (the app's IDs), the fingerprint, prebuild, the build and Metro
      (restarted on a change, as the config is served with the bundle). Each flavour has its own build cache entry;
      the native folder generated for another flavour is regenerated with `prebuild --clean` (config plugins skip what
      is already there). Android IDs include an `applicationIdSuffix` a config plugin adds in build.gradle, and
      `expo run:android` gets `--app-id` for it. MCP: `rn_flavors` lists them (and chooses one), `rn_run_app` takes a
      `flavor`. Found on the way and fixed: development builds (expo-dev-client)
      stayed on their launcher when Metro was not on 8081 — they now open on Dockside's bundler through
      `exp+<slug>://expo-development-client/?url=` (Android starts from the link: one delivered to a launcher still
      starting is ignored); Expo 57 matches `--device` by name only, so emulators are passed by AVD name and phones by
      model; the fingerprint skips version numbers, which some configs make from the clock (a new build number each
      minute rebuilt every run). Verified on a real app (APP_ENV int / qua / prd in app.config.ts, scripts and
      fastlane): INT built, installed as …beautyadvisor.int and launched on the iPad simulator (its sandbox Okta
      sign-in opened, so the flavour reached the JavaScript) and on the Android emulator (QUA's native folder
      regenerated, `.int` suffix, bundle served by Dockside's Metro); a second run of each skipped the native build
      (4-6 s). Native Android productFlavors and iOS schemes (projects without generated native folders) are not
      offered yet.
