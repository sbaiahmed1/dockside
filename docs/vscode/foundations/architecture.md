# Architecture

**Phase:** P0 · **Status:** in progress (layers built and the import boundary checked; one daemon per window, not per
app folder; see the items below). The JetBrains reference section describes the code before the split: most of
`plugin/src/main/kotlin/dev/dockside/` now lives in `core/src/main/kotlin/dev/dockside/`.

## Goal

Fix the shape of the VS Code version before any feature is ported: which process does what, which code is
shared with the JetBrains plugin, and how the pieces talk. The JetBrains plugin runs everything in the IDE's
JVM today. In VS Code the extension host is Node.js, so the Kotlin logic runs in a separate JVM process (the
daemon) and the extension talks to it. The JetBrains plugin keeps running the same Kotlin code in process, so
both IDEs behave the same and a fix in `core` reaches both.

## JetBrains reference

- Build: `settings.gradle.kts` (one module, `plugin`), `plugin/build.gradle.kts` (Kotlin 2.4.21, JDK 25
  toolchain, IntelliJ Platform Gradle plugin 2.20.1, protobuf 3.25.5, gRPC 1.73.0), `gradle.properties`
  (`pluginVersion=0.3.0`, `platformVersion=2026.3`).
- Registration: `plugin/src/main/resources/META-INF/plugin.xml` (tool window, settings page, inspections,
  line marker, external annotator, `dockside-a11y` app starter, three Tools menu actions),
  `plugin/src/main/resources/META-INF/dockside-debugger.xml` (JavaScript debugger support),
  `plugin/src/main/resources/META-INF/dockside-mcp.xml` (IDE MCP toolset).
- Logic: `plugin/src/main/kotlin/dev/dockside/` (33 packages, about 31.5k lines; `ui/` alone is 39
  files and about 8.9k lines of Swing).
- Helpers already outside the IDE:
  - `sim-helper/` (Swift): iOS simulator frames and input. Binary frames on stdout, JSON commands on stdin
    (`sim-helper/Sources/HelperCore/Protocol.swift`). Also decodes H.264 for physical Android phones
    (`--decode-h264`, used by `plugin/src/main/kotlin/dev/dockside/device/android/PhoneScreens.kt`).
  - `android-helper/` (Java, dexed into `plugin/src/main/resources/android/dockside-a11y.jar` by
    `android-helper/build.sh`): the native accessibility tree on Android.
  - `sim-clipboard/` (Objective-C, built into `core/src/main/resources/ios/dockside-sim-clipboard` by
    `sim-clipboard/build.sh`): runs in the simulator to write its clipboard, which `simctl pbcopy` of Xcode 27.3 does not.
  - `runtime-js/` (TypeScript, bundled to `dist/dockside-runtime.js` and copied into the plugin's resources
    under `runtime/`): the code injected into the app. Talks to the IDE through the CDP binding `__dockside`
    and a loopback WebSocket (`runtime-js/src/bridge.ts`, server in
    `plugin/src/main/kotlin/dev/dockside/runtime/RuntimeSockets.kt`, preferred port 47821).
  - `packages/preview` (`dockside-preview`) and `packages/mcp` (`dockside-mcp`). `dockside-mcp` finds a
    running Dockside through `~/.dockside/instances/<pid>.json` (`packages/mcp/src/instances.ts`), written by
    `plugin/src/main/kotlin/dev/dockside/mcp/DocksideMcpServer.kt` (preferred port 47822).

## Core work

The layers, from the device up:

```
 Devices and tools          simctl · devicectl · adb · emulator gRPC · Metro · Xcode / Gradle builds
 Helpers (unchanged)        sim-helper · android-helper · runtime-js (in the app)
 core (Kotlin, new module)  devices, Metro, CDP, runtime bridge, services, audits, release checks
      ├── plugin (JetBrains)   Swing UI, PSI, XDebugger, settings page: calls core in process
      └── daemon (new module)  JSON-RPC 2.0 on stdio + frame WebSocket on 127.0.0.1
             └── vscode/ (TypeScript extension)  webviews, TS compiler API, js-debug, settings
```

Rules that hold the layers apart:

- `core` has no `com.intellij` import. It receives what the IDE gave it before (project root, data folders,
  logger, settings, helper paths) through a `DocksideContext` (see [core-extraction.md](core-extraction.md)).
- `core` reads no source code structure. Everything that used PSI stays in the IDE layer: Kotlin PSI in the
  plugin, the TypeScript compiler API in the extension (see [editor-integration.md](editor-integration.md)).
  `core` gets locations (file, line, column) and returns data; the IDE layer decides what to edit.
- The daemon adds no logic. Each method maps to one `core` call; each event to one `core` flow.
- The extension holds no device or app logic. It renders, it edits code, it starts the debugger.

Processes when VS Code runs Dockside:

| Process | Started by | Lifetime | Talks to |
|---|---|---|---|
| VS Code extension host (Node.js) | VS Code | the window | daemon (stdio), webviews (postMessage) |
| `dockside-daemon` (JVM or native image) | the extension | the window, for the first workspace folder that holds an app (one per folder is not built) | devices, Metro, app, helpers |
| `dockside-sim-helper` | the daemon | one per streamed simulator | daemon (stdio) |
| Metro | the daemon (or the user, reused) | until Stop or window close | app, daemon (HTTP, CDP) |
| js-debug | VS Code, through `vscode.debug.startDebugging` | while attached | the daemon's `CdpProxy` port |
| `dockside-mcp` | the agent | the agent session | daemon's MCP HTTP port, found through the instance file |

Data paths: frames go from `sim-helper` (JPEG) or the emulator gRPC stream (RGB888, encoded to JPEG in the
daemon) to a loopback WebSocket that the device webview reads directly. Control and all other events go over
stdio JSON-RPC to the extension, which forwards what a webview needs by `postMessage`. Details:
[daemon-protocol.md](daemon-protocol.md).

## VS Code surface

- One Dockside webview view in the Secondary Side Bar on the right (device and tool groups, side by side when
  wide, stacked when narrow), plus webview panels for wide tools
  ([extension-shell.md](extension-shell.md), [webview-ui.md](webview-ui.md)).
- Editor features (CodeLens, Diagnostics, CodeActions, `WorkspaceEdit`) are implemented in the extension
  ([editor-integration.md](editor-integration.md)).
- Settings in `contributes.configuration` ([settings.md](settings.md)).

## Sub-features

- [ ] **Layer rules written down and enforced**: nobody adds an IDE import to `core` by mistake. Done:
  `checkIntellijBoundary` in the root `build.gradle.kts` (no `com.intellij.` in `core/src`; exact list in
  `plugin/intellij-imports.txt`), wired to `:plugin:check`. Missing: `javax.swing` / `java.awt` checks (core
  already uses `java.awt.Color`, `Font`, `BasicStroke`), an ESLint rule in `vscode/`, and CI running `check`.
  - core: a Gradle check (or a test) that fails when a file under the `core` module imports `com.intellij`,
    `javax.swing` or `java.awt` other than `java.awt.image` (see the open question on AWT below).
  - protocol: none.
  - extension: an ESLint rule that forbids importing device or CDP code into `vscode/` (only the generated
    protocol types).
  - test: the check runs in CI ([build-ci-release.md](build-ci-release.md)).
- [ ] **One daemon per app** (missing: `findApp()` in `vscode/src/extension.ts` takes the first app folder and
  starts one `DaemonClient`; `HelloParams.root` and `--root` exist): a workspace with several folders gets one daemon per folder that contains a
  React Native app (the same rule as `RnProjectDetector.candidates` in
  `plugin/src/main/kotlin/dev/dockside/project/RnProject.kt`).
  - core: `DocksideContext` carries one project root.
  - protocol: `daemon.hello` returns the root it serves.
  - extension: a map folder → daemon client.
  - test: a multi-root fixture with two apps starts two daemons.
- [ ] **Shared ports across IDEs** (mostly done: `RuntimeSockets` 47821 and `McpEndpoint` 47822 fall back to a
  free port, Metro scans 8081–8181, `HelloResult` reports the ports; missing: a busy-port test): a JetBrains IDE and VS Code open on the same machine must not fight over
  47821 (runtime socket) and 47822 (MCP). Both already fall back to another port when the preferred one is
  taken; the daemon keeps that behaviour.
  - core: unchanged (`RuntimeSockets`, `McpEndpoint` via `McpHost`).
  - protocol: the chosen ports are reported in `daemon.hello`.
  - extension: none.
  - test: start the daemon while the JetBrains sandbox runs; both work.
- [x] **Architecture diagram kept current** (done: the README diagram matches the layers here; nothing checks it): this document and the diagram in `docs/vscode/README.md` change
  together.

## Depends on

Nothing. Every other document depends on this one.

## Acceptance

- On `examples/expo-app`, with the JetBrains plugin built from `core` and the extension running against the
  daemon, the same device list shows in both IDEs.
- `ps` shows one `dockside-daemon` per VS Code window with the app open, and none after the window closes.

## Gaps, risks, open questions

- Two processes per window cost memory: a JVM daemon idles at roughly 100 to 200 MB (to be measured). See
  [daemon-packaging.md](daemon-packaging.md).
- `core` still uses `java.awt.image.BufferedImage` and `javax.imageio` for frames, plus `java.awt.Color`, `Font`,
  `BasicStroke` and `RenderingHints` for reports and preview captures, contrast checks
  (`a11y/PixelContrast.kt`), motion detection and previews. This is headless AWT and works in a plain JVM.
  It matters for GraalVM native-image (see packaging).
- Remote development (SSH, containers, Codespaces) is out of scope: simulators run on the Mac that runs the
  UI. The extension should declare itself a UI extension (`"extensionKind": ["ui"]`); `vscode/package.json`
  has no `extensionKind` yet. Not verified with Context7 yet.
- A Windows or Linux user gets Android only. The daemon must start without `sim-helper` (it already does in
  the plugin: `device/ios/IosDeviceProvider.kt`, now in core, checks `Os.isMac`).
