# Core extraction

**Phase:** P0 · **Status:** in progress (stages A and B done; open: lazy frame decoding and the headless audit's report
parity check)

## Goal

Move the code that does not depend on the IDE out of `plugin/` into a new `core` Gradle module with no
`com.intellij` import, so the JetBrains plugin and the VS Code daemon run the same code. The user of the
JetBrains plugin sees no change. The work is done package by package, and `plugin/src/test` passes after every
step.

## JetBrains reference

- `settings.gradle.kts`: one module today (`include("plugin")`).
- `plugin/build.gradle.kts`: Kotlin 2.4.21, JDK 25 toolchain, protobuf code generation from
  `plugin/src/main/proto/emulator_controller.proto`, the runtime bundle copied into resources
  (`processResources` → `runtime/`), the sim-helper build and signing.
- `gradle.properties`: `kotlin.stdlib.default.dependency=false` (the IDE provides the Kotlin standard library,
  kotlinx.coroutines and kotlinx.serialization at run time).
- `plugin/src/main/kotlin/dev/dockside/`: the 33 packages listed below.
- Resources read from the classpath: `runtime/dockside-runtime.js` (`runtime/RuntimeBridge.kt`),
  `plugin/src/main/resources/android/dockside-a11y.jar` (`a11y/NativeAccessibility.kt`),
  `plugin/src/main/resources/security/gitleaks-rules.json` (`release/GitleaksRules.kt`).

## Core work

### New modules

`settings.gradle.kts` gets `include("core", "daemon")`.

- `core`: plain Kotlin JVM library (`org.jetbrains.kotlin.jvm` and `plugin.serialization` at 2.4.21, JDK 25).
  It takes over the protobuf plugin and `emulator_controller.proto`, and the three resources above
  (`processResources` copies `runtime-js/dist/dockside-runtime.js` into `core`'s resources instead of the
  plugin's).
- `plugin`: `implementation(project(":core"))`. The IntelliJ Platform Gradle plugin puts `core`'s jar in the
  plugin's `lib/`.
- `daemon`: depends on `core`, adds the JSON-RPC server and the frame socket
  ([daemon-protocol.md](daemon-protocol.md)) and is packaged on its own
  ([daemon-packaging.md](daemon-packaging.md)).

### Dependencies the IDE gave for free

The plugin compiles against libraries the IDE ships and bundles none of them. `core` must not bundle them
either when it runs inside the IDE, but the daemon needs real copies.

| Library | In the plugin today | In `core` | In `daemon` |
|---|---|---|---|
| gRPC (`io.grpc:grpc-stub`, `grpc-protobuf` 1.73.0) and Netty (`io.grpc.netty.shaded`, used by `device/android/EmulatorGrpcSession.kt`) | `compileOnly`, run time from `bundledModule("intellij.libraries.grpc")` and `intellij.libraries.grpc.netty.shaded` | `compileOnly` | `implementation`, plus `io.grpc:grpc-netty-shaded:1.73.0` |
| `com.google.protobuf:protobuf-java` 3.25.5 | `compileOnly`, from the IDE's boot class path | `compileOnly` | `implementation` |
| `javax.annotation:javax.annotation-api` 1.3.2 (generated gRPC code) | `compileOnly` | `compileOnly` | `implementation` |
| Kotlin standard library, `kotlinx-coroutines-core`, `kotlinx-serialization-json` | from the platform | `compileOnly` | `implementation`, at the versions of the target IDE (2026.3) |

The versions in `daemon` follow the ones the IDE ships, so `core` behaves the same in both. A Gradle
constraint pins them in one place.

### Abstractions that replace IntelliJ APIs

| IntelliJ API | Used in (outside `ui/`) | Replaced by (in `core`) | JetBrains binding | Daemon binding |
|---|---|---|---|---|
| `Project`, `@Service(PROJECT)`, `project.service()` | almost every service | `DocksideContext`: project root, name, `.dockside` data folder, `CoroutineScope`, a lazy service registry (`ctx.get<DeviceManager>()`) | a project service `DocksideCoreHost` that builds the context; `XService.getInstance(project)` stays as an extension function in the plugin so call sites in `ui/` keep compiling | one context per daemon |
| `@Service(APP)` (`RuntimeSockets`, `PhoneScreens`, `DocksideMcpServer`) | runtime, device, mcp | `DocksideProcess`: process-wide singletons shared by contexts | application service holding it | the daemon's `main` |
| `Disposable`, `Disposer` | device, runtime, project, network, recording, logs, debugger, memory | `AutoCloseable` and `ctx.onClose { }` | the project service disposes the context | closed on `daemon.shutdown` |
| `thisLogger()`, `logger<T>()`, `Logger.getInstance` | cdp, device, project, runtime, many services | `DocksideLog` (`info`, `warn`, `debug`) | IntelliJ `Logger` | stderr (shown in the extension's output channel) and a rolling file |
| `PathManager.getSystemPath/getLogPath/getJarPathForClass` | `project/BuildCache.kt`, `project/RunLog.kt`, `perf/CpuProfiler.kt`, `mcp/DebugTools.kt`, `device/ios/SimHelper.kt` | `DocksidePaths(system, logs, simHelper)` in the context | the same IDE folders as today, `bin/dockside-sim-helper` next to the jar | folders under the extension's global storage, the helper inside the extension package |
| `GeneralCommandLine`, `KillableColoredProcessHandler`, `ProcessListener`, `CapturingProcessHandler`, `OSProcessHandler` | `project/Metro.kt`, `project/AppRunner.kt`, `project/NodeCommands.kt`, `logs/NativeLogService.kt`, `eas/EasService.kt`, `health/HealthService.kt`, `health/ExpoDoctor.kt`, `mcp/ClaudeSetup.kt` | `ManagedProcess`: start with command, env and folder; output as a `SharedFlow` of chunks (stdout, stderr, system); exit as a `Deferred<Int>`; soft stop (SIGINT) then kill of the process tree; a bounded tail. Short commands use `util/Cli.kt` | an adapter `ManagedProcessHandler : ProcessHandler` so `ui/ProcessConsoleTab.kt` keeps its console | output becomes `process/output` events |
| `EnvironmentUtil.getValue("PATH")` | `project/NodeCommands.kt`, `mcp/ClaudeSetup.kt` | `ShellEnvironment` in the context (PATH and the rest of the login shell's variables) | `EnvironmentUtil` | the environment the extension host passes when it starts the daemon |
| `NodeJsInterpreterManager` (by reflection in `project/NodeCommands.kt`) | project | `NodeLocator` in the context (configured node, else PATH) | the IDE's Node interpreter | `dockside.node.path` setting, else PATH |
| `PersistentStateComponent` (`project/DocksideSettings.kt`) | project, debugger, settings | `SettingsStore` holding the same `State` fields as a data class | `DocksideSettings` keeps its `@State`, delegates | values from `contributes.configuration`, pushed by `settings.update` ([settings.md](settings.md)) |
| `PropertiesComponent` (`dockside.lastDevice` in `device/DeviceManager.kt`, `dockside.followEditorCursor` in `inspector/ElementLocator.kt`, `dockside.push.presets` in `settings/PushService.kt`, `dockside.startup.history` in `perf/StartupService.kt`) | device, inspector, settings, perf | `KeyValueStore` in the context: string keys, JSON string values, `get` / `set` / `remove`. The same store takes any later per-project history (startup runs, recent builds, app size history) | `PropertiesComponent`, same keys, so existing users keep their data | `kv.json` in the daemon's per-project data folder (under the extension's storage, not in the repository), written whole and atomically like the MCP instance file; the extension never reads it |
| `FileDocumentManager.unsavedDocuments` (`l10n/TranslationService.kt`) | l10n | an injected `UnsavedTexts` (`(paths) -> Map<path, text>`) | `FileDocumentManager` | `editor.unsavedDocuments` reverse request ([daemon-protocol.md](daemon-protocol.md)) |
| `WriteCommandAction` + `Document.setText` (`l10n/TranslationService.kt`, `health/HealthService.kt`) | l10n, health | an injected `SourceEdits.apply(label, edits) -> Boolean`; `core` computes the edits, the IDE applies them | `WriteCommandAction` | `editor.applyEdits` reverse request |
| JS PSI in `preview/DeclaredProps.kt` (`callCount`, the props type) | preview | an injected `PreviewSource` (`callCount(path)`, `declaredProps(path, line)`) | the existing PSI code | `editor.previewCallCount` and `editor.declaredProps` reverse requests, answered with the TypeScript compiler API ([editor-integration.md](editor-integration.md)) |
| `PasswordSafe` (Figma token, `overlay/DesignOverlayService.kt`) | overlay | `SecretStore` | `PasswordSafe` | the extension's `SecretStorage`, passed in the call that needs it |
| `NotificationGroupManager` (`crash/CrashService.kt`, `settings/DeviceSettingsService.kt`) | crash, settings | `Notifier` (title, text, level, actions by id) | IntelliJ balloon | `editor.notify` request, shown with `showInformationMessage` |
| `SystemInfo.isMac` and friends | `device/ios/IosDeviceProvider.kt`, `device/android/AndroidSdk.kt`, `device/android/RunningEmulators.kt` | `Os` (from `os.name`) | — | — |
| `LowMemoryWatcher` (`memory/MemoryRelief.kt`) | memory | `MemoryRelief.relieve()` stays in core, the trigger is outside | `LowMemoryWatcher` | a heap usage threshold on `MemoryMXBean` |
| `DeviceWindow.showTab`, `TimelinePanel.requestDetail` (calls from `crash/CrashService.kt`, `health/ExpoDoctor.kt`, `health/UpgradeAction.kt`, `mcp/DebugTools.kt` into `ui/`) | crash, health, mcp | `UiRequests` interface (`showTab(name)`, `showTimelineDetail(...)`) | `ui/` implements it | `editor.showTab` request |
| `OpenFileDescriptor`, `LocalFileSystem`, `FileDocumentManager` used to open a location | inspector, l10n | core returns a `StackFrame`; opening is the IDE's job | unchanged UI code | `editor.openLocation` request to the extension |
| `FilenameIndex` (`crash/CrashService.kt`, linking Java frames) | crash | a walk of the app's `android/` folder, cached | — | — |
| `DaemonCodeAnalyzer.restart` (`a11y/AccessibilityService.kt`) | a11y | a `locations` flow (already there) the IDE listens to | plugin restarts highlighting | `a11y/locations` event refreshes diagnostics |

### Frames

`device/Device.kt` defines `Frame(image: BufferedImage, ...)`; every session decodes to an image
(`device/JpegFrames.kt`). The daemon must not decode and re-encode iOS frames. `core` adds an encoded form:
`EncodedFrame(jpeg: ByteArray, width, height, rotation, seq)`, published next to the decoded one and decoded
only when something in `core` reads pixels (audits, contrast, motion, recording) or the plugin paints.
As built: no `EncodedFrame`; `Frame.jpeg` keeps the simulator's JPEG when `JpegFrames.keepEncoded` is on (the
daemon turns it on), and frames are still decoded on publish.
`device/android/EmulatorGrpcSession.kt` asks for `RGB888`; in the daemon those frames are JPEG-encoded once.
`device/StreamDemand.kt` keys demand by window; in VS Code the key is the webview's visibility.

### Package-by-package move list

Counts are files / lines, from the current tree. "IntelliJ APIs" lists imports and fully qualified uses.
Row numbers are for reference; the order of the moves is in the next section.

| # | Package | Size | IntelliJ APIs used | Goes to `core` | Stays in the IDE layer |
|---|---|---|---|---|---|
| 1 | `util` | 1 / 70 | none | `Cli.kt` as is | — |
| 2 | `cdp` | 6 / 842 | `thisLogger` (`CdpClient`, `MiniWebSocketServer`), `logger<CdpProxy>()` | all | — |
| 3 | `device/**` | 21 / 2461 | `thisLogger` (8 files), `SystemInfo`, `Disposable`, `@Service`, `ApplicationManager`, `PathManager` (`ios/SimHelper.kt`), `PropertiesComponent` (`DeviceManager.kt`), IDE gRPC | all, with `EncodedFrame`, injected helper path, gRPC from `core`'s own declaration | — |
| 4 | `project` + `runtime` (they import each other: `project/Metro.kt` uses `RuntimeBridge`, `runtime/RuntimeBridge.kt` uses `AppRunner` and `MetroService`) | 10 / 1400 + 2 / 663 | process handlers, `PathManager`, `EnvironmentUtil`, `NodeJsInterpreterManager`, `PersistentStateComponent`, `guessProjectDir`, `@Service`, `Disposable`, `thisLogger` | `AppIdentity`, `AppRunner`, `BuildCache`, `Flavors`, `FlavorService`, `Metro`, `NodeCommands`, `RnProject`, `RunLog`, settings state, `RuntimeBridge`, `RuntimeSockets`, `settings/AndroidFingerprint.kt` (used by `AppRunner`) | `DocksideSettings` as a thin `PersistentStateComponent` |
| 5 | `logs` | 2 / 327 | `KillableColoredProcessHandler` (`NativeLogService.kt`), `@Service`, `Disposable` | all | — |
| 6 | `network` | 3 / 592 | `@Service`, `Disposable`, `thisLogger` | all | — |
| 7 | `router`, `state`, `storage`, `renders`, `components`, `apptools` | 1 file each | `@Service`, `thisLogger` | all | — |
| 8 | `crash` | 1 / 213 | notifications, `FilenameIndex`, `DeviceWindow.showTab` | all, through `Notifier` and `UiRequests` | — |
| 9 | `recording` | 1 / 311 | `@Service`, `Disposable` | all | — |
| 10 | `perf` | 4 / 1175 | `@Service`, `PropertiesComponent` (`StartupService.kt`), `PathManager` (`CpuProfiler.kt`) | all | — |
| 11 | `timeline` | 2 / 481 | `@Service` | all (`BugReport.kt` is already pure) | — |
| 12 | `bundle` | 2 / 278 | `@Service`, `Logger` | all | — |
| 13 | `release` | 9 / 1993 | `@Service`, `thisLogger` | all, with the gitleaks rules resource | — |
| 14 | `eas` | 1 / 157 | `CapturingProcessHandler` | all, on `Cli` | — |
| 15 | `overlay` | 3 / 609 | `@Service`, `PasswordSafe` | all, through `SecretStore` | — |
| 16 | `testing` | 2 / 984 | `@Service`, `LocalFileSystem.refreshAndFindFileByIoFile` (`FlowRecorder.kt`) | all; the refresh becomes a `files/changed` event | — |
| 17 | `settings` | 4 / 792 | notifications (`DeviceSettingsService.kt`), `PropertiesComponent` (`PushService.kt`), Kotlin UI DSL (`DocksideConfigurable.kt`) | `DeviceSettingsService`, `PushService`, `AndroidFingerprint` | `DocksideConfigurable.kt` |
| 18 | `l10n` | 4 / 1069 | `FileDocumentManager`, `WriteCommandAction`, `OpenFileDescriptor` (`TranslationService.kt`), PSI (`HardcodedTextInspection.kt`) | `Translations.kt`, `LocalizationService.kt`, `TranslationService` reading through an injected `(File) -> String` (it already builds one with `readerOf`) and returning edits instead of writing | `HardcodedTextInspection.kt`, the unsaved-document reader, applying edits |
| 19 | `health` | 8 / 810 | PSI and JSON PSI (inspections), `WriteCommandAction` and `OSProcessHandler` (`HealthService.kt`), actions | `ProjectHealth`, `NewArchitecture`, `UpgradeAssistant`, `HealthService` returning new file texts, `ExpoDoctor` runner | `ProjectHealthInspection`, `LegacyArchitectureInspection`, `UpgradeAction`, `RunExpoDoctorAction`, applying edits |
| 20 | `a11y` | 13 / 2956 | `@Service`; PSI in `AccessibilityService.spreadsProps`; `ApplicationStarter` (`HeadlessAudit.kt`); `a11y/editor/*` | `AccessibilityService` (with `spreadsProps` as a text scan of the tag's opening line range), `Baseline`, `ConformanceReport`, `Consistency`, `Exports`, `MotionDetector`, `NativeAccessibility` (with the jar resource), `PixelContrast`, `TalkBackWalk`, the audit logic of `HeadlessAudit` | `a11y/editor/*`, the `ApplicationStarter` shell around the headless audit |
| 21 | `inspector` | 2 / 300 | `OpenFileDescriptor`, `LocalFileSystem` (`InspectorService.kt`); caret listener and PSI (`ElementLocator.kt`) | `InspectorService` returning locations; `ElementLocator.elementsAt(file, line, column)` | caret following, the JSX tag lookup |
| 22 | `style` | 1 / 189 | JS PSI, `WriteCommandAction` | `StyleService.get`, `set`, `location` | `writeToCode` and its helpers |
| 23 | `preview` | 5 / 872 | JS PSI (`DeclaredProps.kt`, `PreviewLineMarkerProvider.kt`) | `PreviewService`, `PreviewCapture`, `ScreenTour`; `DeclaredProps.classify`, `defaults` and `splitUnion` (pure text) | `PreviewLineMarkerProvider`, the PSI half of `DeclaredProps` |
| 24 | `memory` | 1 / 36 | `LowMemoryWatcher` | `relieve()` | the watcher |
| 25 | `debugger` | 2 / 192 | `XDebugger`, `RunContentManager` (`webstorm/WebStormJsDebuggerSupport.kt`), `@Service` (`DebugService.kt`) | the `CdpProxy` lifecycle and auto-attach logic of `DebugService`, behind the existing `JsDebuggerSupport` interface | `WebStormJsDebuggerSupport` |
| 26 | `mcp` | 6 / 1807 | `ApplicationInfo`, `ProjectManager`, `ProjectCloseListener`, `PluginAwareClassLoader` (`DocksideMcpServer.kt`); `PathManager` (`DebugTools.kt`); `CapturingProcessHandler`, `EnvironmentUtil` (`ClaudeSetup.kt`); the IDE MCP API (`DocksideMcpToolset.kt`) | `DocksideTools`, `DebugTools`, `McpEndpoint`, `McpHttp`, `DocksideMcpServer` (IDE name, version and project list injected), `ClaudeSetup` | `DocksideMcpToolset`, `ConnectClaudeAction` |
| 27 | `DataFolderMigration.kt` | 1 / 24 | `ProjectActivity` | `migrate(root)` | the startup activity |
| — | `ui` | 39 / 8945 | Swing and the platform UI | nothing | all of it |

### Order of moves

The packages import each other a lot. Measured on the current tree (imports of `dev.dockside.*` between
packages, `ui/` left out), 22 packages form one cycle: `a11y`, `apptools`, `bundle`, `components`, `crash`,
`debugger`, `inspector`, `l10n`, `logs`, `mcp`, `network`, `perf`, `preview`, `project`, `release`,
`router`, `runtime`, `settings`, `state`, `storage`, `style`, `timeline`. Most of those edges come from the
files that stay in the IDE layer (`a11y/HeadlessAudit.kt` uses `debugger.DebugService`,
`settings/DocksideConfigurable.kt` uses `mcp.ClaudeSetup`, and so on) and from calls into `ui/`
(`crash/CrashService.kt` and `mcp/DebugTools.kt`). Once those files are split off, only three groups still
import each other and must move together:

- `project`, `runtime` and the core half of `settings`;
- `router` and `timeline`;
- `a11y`, `components`, `inspector`, `preview` and `style` (core halves).

So the work has two stages. Each step is one commit (`refactor(core): …`) and ends with
`./gradlew :plugin:test` green, plus the device tests (`DOCKSIDE_DEVICE_TESTS=1`) on steps that touch devices,
processes or the runtime, and a check by hand with `./gradlew :plugin:runIde` on `examples/expo-app`.

Stage A, inside `plugin/` (nothing moves between modules yet):

1. Create `core` and `daemon` (empty), the dependency table above, and a check that lists every file of
   `plugin/` still importing `com.intellij` outside the IDE-layer allow list. The list only shrinks.
2. Add `DocksideContext`, `DocksideLog`, `DocksidePaths`, `ManagedProcess`, `ShellEnvironment`,
   `NodeLocator`, `SettingsStore`, `KeyValueStore`, `SecretStore`, `Notifier`, `UiRequests` and `Os` to `core`,
   and `DocksideCoreHost` with the IntelliJ bindings to the plugin.
3. Split the IDE halves out of mixed files: `ElementLocator` (caret), `StyleService.writeToCode`,
   `DeclaredProps` (PSI), `TranslationService` (documents), `HealthService` (writes), `HeadlessAudit`
   (starter), `DebugService` (XDebugger part is already separate), `DocksideMcpServer` (IDE name, projects).
4. Replace IntelliJ APIs in the files that will move, package by package in the order of stage B.

Stage B, moving to `core` in dependency order (a group moves in one commit):

5. `util`, then `cdp`.
6. `device/**` and `emulator_controller.proto`. `SimHelper.locate()` takes the path from `DocksidePaths`.
7. `project` + `runtime` + `settings` (core half). Metro, the build and native logs run on `ManagedProcess`;
   `ui/ProcessConsoleTab.kt` switches to the adapter. This is the largest step.
8. `logs`, `network`, `recording`, `perf`, `state`, `storage`, `crash`.
9. `router` + `timeline`.
10. `a11y` + `components` + `inspector` + `preview` + `style` (core halves).
11. `apptools`, `renders`, `bundle`, `release`, `eas`, `health` (core half), `l10n` (core half), `overlay`,
    `testing`, `memory`, the `debugger` core half, `DataFolderMigration`.
12. `mcp` (it imports almost everything).
13. Remove the `getInstance(project)` shims that no caller uses any more.

## VS Code surface

None directly. This work is what lets the daemon exist.

## Sub-features

- [x] **Module split**: `core` and `daemon` exist and the plugin builds against `core`.
  - core: Gradle files, dependency constraints, proto generation moved.
  - protocol: none.
  - extension: none.
  - test: `./gradlew :plugin:buildPlugin` and the ZIP check of `.github/workflows/plugin.yml` (sim-helper in
    `bin/`, `runtime/dockside-runtime.js` in a jar of `lib/`) still pass; the jar is now `core`'s.
- [x] **Context and bindings**: every abstraction in the table above, with its IntelliJ binding.
  - core: the interfaces and the service registry.
  - protocol: none.
  - extension: none.
  - test: unit tests for `ManagedProcess` (output order, soft stop, kill of a child tree, exit code).
- [x] **Stage A: IDE halves split off** and IntelliJ APIs replaced in place.
  - core: the allow list of files that may import `com.intellij` ends up as the "Stays in the IDE layer"
    column.
  - protocol: none.
  - extension: none.
  - test: `plugin/src/test` green after each step.
  - progress: step 3 done. The IDE halves are in `plugin/.../dev/dockside/ide/`: `EditorCursorFollower`,
    `StyleCodeWriter`, `PsiCodeModel`, `IntellijEditors`, `IntellijJsDebugger`, `DocksideAuditStarter`,
    `DocksideMcpServer`. `UnsavedTexts`, `SourceEdits` and opening a location became one core interface,
    `Editors` (`core/code/Editors.kt`), with `DiskEditors` for hosts without editors. The debugger is
    `JsDebugger` (`core/debug`), and the MCP endpoint, its tool types and the instance file are in `core/mcp`.
    `DocksideHost.shellEnvironment()` lets `ManagedProcess` start commands from the login shell's
    environment.
  - progress: step 4 done. The project services take a `DocksideContext` and declare a `ServiceKey`
    companion; the plugin's `DocksideCoreHost` builds the context with the IntelliJ bindings
    (`ide/IntellijBindings.kt`, `IntellijEditors`, `PsiCodeModel`, `IntellijJsDebugger`, `DocksideSettings`).
    Application services became `DocksideProcess` singletons. `ProjectSettings` is in `core/settings`.
    Metro, builds, native logs, EAS, expo-doctor and `claude mcp add` run on `CommandLine` and
    `ManagedProcess`; the consoles show them through `ide/ManagedProcessHandler`. The MCP tools take a
    `DocksideContext`. Inspections, the annotator, the line marker, the WebStorm debugger, the IDE's MCP
    toolset, `ConnectClaudeAction` and the settings page moved under `dev.dockside.ide`. Every file in the
    allow list is now in `dev.dockside.{ui,ide,host}`. Stage B (moving packages to `core`) is next.
- [x] **Stage B: packages moved** in the order of steps 5 to 12.
  - core: one commit per step, moves only (no code change in the same commit, so review is easy).
  - protocol: none.
  - extension: none.
  - test: `plugin/src/test` green after each; the 32 test files that use the IntelliJ test framework
    (for example `features/PluginFeaturesIntegrationTest.kt`, `runtime/AppRuntimeIntegrationTest.kt`) stay in
    the plugin; pure tests (for example `device/JpegFramesTest.kt`, `cdp/CdpProxyTest.kt`,
    `runtime/RuntimeSocketsTest.kt`, `project/FlavorsTest.kt`) move to `core/src/test` with their package.
  - progress: done. Every package except `ui`, `ide` and `host` is in `core`, under its old name
    (`dev.dockside.device`, `dev.dockside.project`, ...), so callers did not change. Along the way:
    - `core` generates the emulator's gRPC code from `emulator_controller.proto` and compiles against
      gRPC, Netty and protobuf (`compileOnly`; its tests get them at run time). It bundles runtime-js
      (`buildRuntimeJs`) and holds the resources `android/dockside-a11y.jar` (`android-helper/build.sh`
      writes it there) and `security/gitleaks-*`. The plugin ZIP ships them in `lib/core-<version>.jar`.
    - Tests that used `BasePlatformTestCase` only to get a project run in `core` as JUnit 4 tests on
      `testContext()` (`core/src/test/.../core/TestContexts.kt`: in-memory stores, a temporary root):
      `RunLogTest`, `MetroDiscoveryTest`, `FlavorsTest`, `NetworkBudgetTest`, `FlowRecorderTest`,
      `EasServiceTest`. `DOCKSIDE_DEVICE_TESTS=1 ./gradlew :core:test` runs the device tests from `core`.
    - The plugin's tests compile with `core`'s jar as a friend path, so the IDE integration tests still
      reach `internal` members of the code they test.
    - Smart casts do not cross modules: three UI sites read a property from `core` into a local first.
    - Step 13 had nothing to remove: services never got per-class `getInstance(project)` shims; the UI
      uses the one generic `ServiceKey<T>.getInstance(project)` in `host/DocksideCoreHost.kt`.
- [ ] **Encoded frames**: `EncodedFrame` beside `Frame`, decoded lazily. Partial: `Frame.jpeg` with
  `JpegFrames.keepEncoded`, iOS simulator only. Missing: lazy decoding, JPEG passthrough for a physical Android
  phone (`PhoneScreens` decodes, the daemon re-encodes), and a test that an unread frame is never decoded.
  - core: iOS and physical Android sessions keep the JPEG they receive; emulator frames encoded on demand.
  - protocol: feeds `device/frame` ([daemon-protocol.md](daemon-protocol.md)).
  - extension: none.
  - test: `device/JpegFramesTest.kt` and a new test that a frame is not decoded when nothing reads pixels.
- [ ] **Headless audit without an IDE**: the logic of `a11y/HeadlessAudit.kt` callable from `core`. Done:
  `core/.../a11y/HeadlessAudit.kt`, the plugin's `ide/DocksideAuditStarter.kt`, the daemon's `AuditCommand.kt`.
  Missing: the check that `dockside-daemon a11y` gives the same report as `runA11yAudit` on `examples/expo-app`.
  - core: an entry point that takes the app root, platform and output folder.
  - protocol: the daemon exposes it as a command-line mode (`dockside-daemon a11y …`).
  - extension: none.
  - test: the plugin's `runA11yAudit` task and the daemon mode give the same report on `examples/expo-app`.

## Depends on

- [architecture.md](architecture.md).

## Acceptance

- `grep -rl "import com.intellij" core/` finds nothing.
- The plugin, built from `core`, passes `./gradlew :plugin:test` and, with `DOCKSIDE_DEVICE_TESTS=1`, the
  device tests on the iOS simulator and the Android emulator.
- `runIde` on `examples/expo-app`: run the app, touch it, see logs, inspect an element, write a style back,
  run an audit. Everything behaves as before the split.

## Gaps, risks, open questions

- Class loading: if `core` ever bundles a library the IDE also ships (gRPC, coroutines, serialization), the
  plugin gets two copies and fails at run time with linkage errors. `compileOnly` in `core` and
  `implementation` only in `daemon` avoids this; the ZIP check should also fail when such a jar appears in
  `lib/`.
- The test compile workaround in `plugin/build.gradle.kts` (`compileTestKotlin` not incremental because a
  function moved to a superclass) will be needed for `core`'s classes too: the plugin tests compile against
  them.
- `ManagedProcess` must match `KillableColoredProcessHandler` closely enough that Metro still stops cleanly
  (SIGINT first). Verify on both platforms.
- `spreadsProps` as a text scan may differ from the PSI check on unusual JSX. Keep the PSI version in the
  plugin if the audit tests show a difference.
- 32 of the 73 test files use the IntelliJ test framework. They stay where they are; `core` needs its own
  tests for what it now owns.
