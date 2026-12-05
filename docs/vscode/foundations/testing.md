# Testing

**Phase:** P0 · **Status:** not started

## Goal

Know that the VS Code version works, and that the JetBrains plugin keeps working while code moves into
`core`. Tests sit at four levels: `core` unit tests in Kotlin, protocol contract tests for the daemon,
extension tests in TypeScript (unit and inside VS Code), and device tests on the iOS simulator and the Android
emulator. Every feature document's "Acceptance" section is the manual check on top.

## JetBrains reference

- `plugin/src/test/kotlin/dev/dockside/`: 73 test files. 32 use the IntelliJ test framework or IntelliJ classes
  (for example `features/PluginFeaturesIntegrationTest.kt`, `runtime/AppRuntimeIntegrationTest.kt`,
  `runtime/DebuggerIntegrationTest.kt`, `project/AppRunnerIntegrationTest.kt`, the `ui/*RenderTest.kt` files, the
  inspection tests `a11y/editor/AccessibilityJsxInspectionTest.kt`, `l10n/HardcodedTextInspectionTest.kt`,
  `health/LegacyArchitectureInspectionTest.kt`, and `preview/DeclaredPropsTest.kt`). The others are plain JUnit
  4 (`junit:junit:4.13.2`), for example `device/JpegFramesTest.kt`, `device/StreamDemandTest.kt`,
  `cdp/CdpProxyTest.kt`, `runtime/RuntimeSocketsTest.kt`, `project/FlavorsTest.kt`, `mcp/McpEndpointTest.kt`.
- Test data: `plugin/src/test/resources/a11y/` (native accessibility trees).
- Device tests are switched on and pointed by environment variables, read in `plugin/build.gradle.kts`
  (`tasks.test`): `DOCKSIDE_DEVICE_TESTS`, `DOCKSIDE_TEST_PLATFORM`, `DOCKSIDE_TEST_DEVICE`, `DOCKSIDE_TEST_OUT`,
  `DOCKSIDE_A11Y_ONLY`, `DOCKSIDE_L10N_ROOT`, `DOCKSIDE_FLAVOR_ROOT`, `DOCKSIDE_FLAVOR_APP`, `DOCKSIDE_FLAVOR`.
  With `DOCKSIDE_DEVICE_TESTS=1` the test task is never up to date.
- TypeScript tests with vitest 3.2.4: `runtime-js/test/` (one file per runtime module) and
  `packages/mcp/test/`.
- Swift tests: `sim-helper/Tests/HelperCoreTests/`.
- No workflow runs any of these today (`.github/workflows/plugin.yml` only builds).

## Core work

- Pure tests move with their package into `core/src/test` (same JUnit 4), step by step with
  [core-extraction.md](core-extraction.md). Tests that need the IDE stay in `plugin/src/test` and keep testing
  the plugin on top of `core`.
- New `core` tests for what the IDE used to provide: `ManagedProcess` (output order, soft stop, tree kill,
  exit code), `KeyValueStore` (atomic write, concurrent writers), `ShellEnvironment`, `EncodedFrame` (no decode
  when nothing reads pixels).
- Device tests that do not need the IDE (device list, sessions, Metro, runtime connection) move to `core` with
  the same `DOCKSIDE_*` variables, so they run without an IDE sandbox.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `test.reset` | request (only with `--test-mode`) | `{}` → `{}`: clears services' state between contract tests |

## VS Code surface

- **Unit tests** (vitest, Node): the protocol client, the message bus, the editor layer
  ([editor-integration.md](editor-integration.md)), app detection, settings mapping. Webview components with
  vitest and `jsdom`.
- **Integration tests** with `@vscode/test-cli` and `@vscode/test-electron` (verified with Context7:
  `.vscode-test.mjs` with `files`, `workspaceFolder`, `launchArgs`, `version`; `runTests` downloads and starts
  VS Code; macOS needs no display server). Workspace: `examples/expo-app`; `launchArgs: ["--disable-workspace-trust"]`
  for the trusted run, plus a run that keeps trust on to check the untrusted state.
- Mocha (the test CLI's runner) inside VS Code: activation, commands registered, views created, daemon started
  and stopped, diagnostics and CodeLens on fixture files, a `WorkspaceEdit` applied.

## Sub-features

- [ ] **Core unit tests** moved and added.
  - core: tests listed above.
  - protocol: none.
  - extension: none.
  - test: `./gradlew :core:test` in CI.
- [ ] **Plugin tests stay green** after every extraction step.
  - core: none.
  - protocol: none.
  - extension: none.
  - test: `./gradlew :plugin:test`; device tests with `DOCKSIDE_DEVICE_TESTS=1` on both platforms before each
    step that touches devices, processes or the runtime.
- [ ] **Protocol contract tests** (Kotlin, in `daemon`): the daemon started in process on piped streams; each
  registry method called with valid and invalid input; events checked against their serializers; error codes;
  cancellation; handshake mismatch.
  - core: fakes for device providers and the runtime bridge (no device needed).
  - protocol: `--test-mode`, `test.reset`.
  - extension: none.
  - test: `./gradlew :daemon:test`.
- [ ] **Client contract test** (TypeScript): the extension's `DaemonClient` against the real daemon in
  `--test-mode`, so both sides of the generated types are exercised.
  - test: part of `npm test` in `vscode/`, given a built daemon.
- [ ] **Parity checks**: the same scenario through the plugin and through the daemon gives the same data (for
  example the accessibility report on `examples/expo-app`, the store checks, the bundle analysis). Shared JSON
  fixtures where rules exist twice (accessibility JSX rules, see [editor-integration.md](editor-integration.md)).
  - test: one fixture file read by a Kotlin test and a TypeScript test.
- [ ] **Extension unit tests** (vitest).
  - test: `npm test` in `vscode/`.
- [ ] **Extension integration tests** (`@vscode/test-cli`).
  - test: `npm run test:integration` in CI on `macos-latest`.
- [ ] **Device tests through VS Code**: with `DOCKSIDE_DEVICE_TESTS=1`, the integration suite boots the named
  device, runs the example app, taps through the device webview's bus, and checks logs arrive. Run by hand on a
  Mac with Xcode and the Android SDK, not in CI at first.
  - test: the P1 exit criterion of `docs/vscode/README.md` (run, touch, logs, breakpoint) as one test.
- [ ] **Webview visual checks**: screenshots of key panels in light and dark themes compared with stored
  images, like the plugin's `ui/*RenderTest.kt`.
  - test: a small set (Device, Logs, Network, Styles) to start.

Rules for every device test, carried over from how the plugin is tested: a test never stops a Metro it did not
start (a developer's bundler on 8081 keeps running), never restarts the simulator or SpringBoard the developer
is using, and cleans up only what it created.

## Depends on

- [core-extraction.md](core-extraction.md), [daemon-protocol.md](daemon-protocol.md),
  [extension-shell.md](extension-shell.md), [build-ci-release.md](build-ci-release.md).

## Acceptance

- CI on a pull request runs `:core:test`, `:daemon:test`, `:plugin:test`, the `runtime-js`, `packages/mcp` and
  `vscode` unit tests, and the VS Code integration tests, and fails if any fails.
- On a Mac with a booted iOS simulator and a running Android emulator, the device suite passes through VS Code
  on both, with `examples/expo-app`.

## Gaps, risks, open questions

- GitHub's macOS runners have simulators but running the Android emulator there (nested virtualisation on
  Apple silicon runners) is not verified. Device tests stay manual until a runner that can do both is found.
- The plugin tests that use the IntelliJ test framework download WebStorm in CI (no `localIdePath` there); that
  adds time to every run. Cache the Gradle and IDE downloads.
- Driving a webview from an integration test (clicking inside it) has no official API. Tests go through the
  message bus instead of real clicks; the visual checks cover the rendering.
- The VS Code version used by the integration tests (`stable` by default) moves; pin it to the minimum
  `engines.vscode` for one run and `stable` for another.
