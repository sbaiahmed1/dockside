# Dockside for VS Code: plan

Dockside runs today in WebStorm and IntelliJ IDEA (`plugin/`). This folder plans the VS Code version: one
document per feature, each with the steps to build every part of it. Items are ticked once they work in
VS Code and have been checked on the iOS simulator and the Android emulator.

## Strategy: one core, two IDEs

The logic that does not depend on the IDE (devices, Metro, the Chrome DevTools Protocol (CDP), the injected
runtime, audits, release checks, profiling) moves out of `plugin/` into a **`core`** Gradle module with no
`com.intellij` imports. Then:

- The **JetBrains plugin** keeps using `core` in the same process, so it behaves as before.
- A **`daemon`** module wraps `core` in a standalone process that speaks JSON-RPC.
- The **VS Code extension** (TypeScript, in `vscode/`) starts the daemon, shows the UI in webviews and
  handles the editor parts (diagnostics, CodeLens, source edits) itself.

These parts are already independent of the IDE and are reused as they are: `sim-helper/`, `android-helper/`,
`runtime-js/`, `packages/preview` (`dockside-preview`) and `packages/mcp` (`dockside-mcp`).

```
 sim-helper · android-helper · runtime-js · adb · simctl · emulator gRPC · Metro
                              │
                         core (Kotlin)
                    ┌─────────┴──────────┐
        JetBrains plugin           daemon (JSON-RPC + frame WebSocket)
        (in process, Swing)                 │
                                  VS Code extension (TypeScript, webviews)
```

Details: [foundations/architecture.md](foundations/architecture.md).

## Conventions used in every document

- Each document follows [_template.md](_template.md) and keeps its eight headings.
- Daemon requests are named `<domain>.<verb>` (`device.list`, `network.setRules`). Events are named
  `<domain>/<event>` (`device/frame`, `log/entry`).
- VS Code command ids are `dockside.<verb>`, settings are `dockside.<area>.<name>`, and the Dockside
  panel's webview type is `dockside.panel`.
- Paths are relative to the repository root.

## Decisions that affect several documents

- **Two-stage extraction.** The Kotlin packages import each other in one cycle. First the IntelliJ APIs are
  replaced inside `plugin/`. Then the code moves to `core` in dependency order, one commit per step. Three
  groups have to move together: {project, runtime, settings}, {router, timeline} and {a11y, components,
  inspector, preview, style}. See [foundations/core-extraction.md](foundations/core-extraction.md).
- **Libraries the IDE supplies** (gRPC, Netty, protobuf, Kotlin stdlib, coroutines, serialization) are
  `compileOnly` in `core`. Only the daemon bundles them.
- **Daemon packaging:** a jlink'd JRE with an AppCDS archive, not GraalVM native-image. It is signed and
  notarized with the existing sim-helper tasks. The CI accessibility audit becomes `dockside-daemon a11y …`.
  See [foundations/daemon-packaging.md](foundations/daemon-packaging.md).
- **Frames:** `core` gets a raw JPEG frame type, so the daemon passes sim-helper JPEGs through without
  re-encoding. `MiniWebSocketServer` gains binary send.
- **Daemon → extension requests** all live in the `editor.*` domain: `editor.unsavedDocuments`,
  `editor.applyEdits`, `editor.previewCallCount`, `editor.declaredProps`, `editor.openLocation`,
  `editor.showTab`, `editor.notify`, `editor.secret`. See
  [foundations/daemon-protocol.md](foundations/daemon-protocol.md).
- **`PropertiesComponent`** is replaced by a daemon-side `KeyValueStore`, which keeps startup history,
  recent builds and app size history.
- **MCP:** the daemon hosts the same HTTP endpoint and writes `~/.dockside/instances/<pid>.json` with
  `ide: "vscode"`, so `dockside-mcp` works unchanged. VS Code's
  `lm.registerMcpServerDefinitionProvider` is added on top. See [agents/mcp.md](agents/mcp.md).

## Open questions to settle early

- ~~Can a webview open `ws://127.0.0.1` for frames?~~ **Answered: yes**, at 60 fps with real iOS simulator frames,
  when the webview's CSP lists the socket in `connect-src`. Its `Origin` is `vscode-webview://<random id>`, which
  changes per session, so the daemon checks the scheme and its key. `postMessage` stays the fallback.
  ([foundations/spike-results.md](foundations/spike-results.md), Spike A)
- ~~js-debug attach to Hermes?~~ **Answered: yes, with conditions.** `type: "node"` with `websocketAddress` (not
  `chrome`), empty `skipFiles`, the proxy keeps Metro's `sourcePaths=absolute` rewrite, and the proxy retries
  breakpoints on the next lines where Hermes has no location. Android, stepping and reattach are still to check.
  ([foundations/spike-results.md](foundations/spike-results.md), Spike B; [run-debug/debugger.md](run-debug/debugger.md))
- Does VS Code's MCP client accept plain JSON replies with no session id? ([agents/mcp.md](agents/mcp.md))
- No CI job runs tests today. The new `vscode.yml` adds the first one.
  ([foundations/build-ci-release.md](foundations/build-ci-release.md))

## Roadmap

| Phase | Goal | Leaves the phase when |
|---|---|---|
| **P0 Foundations** | `core` extracted, daemon and protocol, packaging, extension shell, webview kit, CI | The JetBrains plugin tests still pass on `core`; the extension starts the daemon and lists devices |
| **P1 MVP** | Device, Run, Flavours, Logs, Debugger, Settings | Run the example app from VS Code, touch it, see its logs, stop at a breakpoint |
| **P2 Daily use** | Network, Crashes, Router, Device settings, Element inspector, Components, Styles | The run-debug and inspect tools used every day are there |
| **P3 Depth** | Previews, Accessibility, Design, Animations, Timeline, Bug report, CPU, Performance, State, Storage, App tab, Recording, Mirror and tests | Parity with the README feature list apart from Ship |
| **P4 Ship, agents, release** | Every `ship/` document, MCP, VS Code Marketplace and Open VSX | Published |

## Parity table

| Feature | Document | Phase | Core move | Editor API needed | Status |
|---|---|---|---|---|---|
| Architecture | [foundations/architecture.md](foundations/architecture.md) | P0 | — | — | not started |
| Core extraction | [foundations/core-extraction.md](foundations/core-extraction.md) | P0 | all pure packages | — | in progress |
| Daemon protocol | [foundations/daemon-protocol.md](foundations/daemon-protocol.md) | P0 | new `daemon` module | — | in progress |
| Daemon packaging | [foundations/daemon-packaging.md](foundations/daemon-packaging.md) | P0 | — | — | in progress |
| Extension shell | [foundations/extension-shell.md](foundations/extension-shell.md) | P0 | — | activation, views, status bar | in progress |
| Webview UI kit | [foundations/webview-ui.md](foundations/webview-ui.md) | P0 | — | webviews | in progress |
| Editor integration | [foundations/editor-integration.md](foundations/editor-integration.md) | P0 | — | TS compiler API, Diagnostics, CodeLens, CodeActions | not started |
| Settings | [foundations/settings.md](foundations/settings.md) | P1 | `DocksideSettings` | `contributes.configuration` | not started |
| Build, CI and release | [foundations/build-ci-release.md](foundations/build-ci-release.md) | P0 | — | — | not started |
| Testing | [foundations/testing.md](foundations/testing.md) | P0 | — | `@vscode/test-electron` | not started |
| Device | [run-debug/device.md](run-debug/device.md) | P1 | `device/**` | webview | not started |
| Run | [run-debug/run.md](run-debug/run.md) | P1 | `project/` | pseudoterminal, status bar | in progress |
| Flavours | [run-debug/flavours.md](run-debug/flavours.md) | P1 | `project/Flavors.kt` | QuickPick | not started |
| Debugger | [run-debug/debugger.md](run-debug/debugger.md) | P1 | `cdp/CdpProxy.kt` | debug API (js-debug attach) | not started |
| Logs | [run-debug/logs.md](run-debug/logs.md) | P1 | `logs/` | webview, open file at line | not started |
| Network | [run-debug/network.md](run-debug/network.md) | P2 | `network/` | webview, clipboard | not started |
| Crashes | [run-debug/crashes.md](run-debug/crashes.md) | P2 | `crash/` | notifications | not started |
| Router | [run-debug/router.md](run-debug/router.md) | P2 | `router/` | webview | not started |
| Device settings | [run-debug/device-settings.md](run-debug/device-settings.md) | P2 | `settings/DeviceSettingsService.kt` | QuickPick or webview | not started |
| Mirror and test recording | [run-debug/mirror-and-test-recording.md](run-debug/mirror-and-test-recording.md) | P3 | `testing/` | webview | not started |
| Element inspector | [inspect/element-inspector.md](inspect/element-inspector.md) | P2 | `inspector/` | selection events, TS AST | not started |
| Components tree | [inspect/components-tree.md](inspect/components-tree.md) | P2 | `components/` | webview | not started |
| Styles | [inspect/styles.md](inspect/styles.md) | P2 | `style/`, `overlay/LayoutOverlayService.kt` | TS AST, `WorkspaceEdit` | not started |
| Component previews | [inspect/component-previews.md](inspect/component-previews.md) | P3 | `preview/` | CodeLens, TS types | not started |
| Accessibility | [inspect/accessibility.md](inspect/accessibility.md) | P3 | `a11y/` | Diagnostics, CodeActions | not started |
| Design overlay | [inspect/design-overlay.md](inspect/design-overlay.md) | P3 | `overlay/DesignOverlayService.kt` | webview | not started |
| Animations | [inspect/animations.md](inspect/animations.md) | P3 | `overlay/AnimationService.kt` | webview | not started |
| Timeline | [understand/timeline.md](understand/timeline.md) | P3 | `timeline/` | webview | not started |
| Bug report | [understand/bug-report.md](understand/bug-report.md) | P3 | `timeline/BugReport.kt` | save dialog | not started |
| CPU profiler | [understand/cpu-profiler.md](understand/cpu-profiler.md) | P3 | `perf/CpuProfiler.kt` | webview, open file at line | not started |
| Performance | [understand/performance.md](understand/performance.md) | P3 | `perf/`, `renders/` | webview | not started |
| State | [understand/state.md](understand/state.md) | P3 | `state/` | webview | not started |
| Storage | [understand/storage.md](understand/storage.md) | P3 | `storage/` | webview | not started |
| App tab | [understand/app-tab.md](understand/app-tab.md) | P3 | `apptools/` | webview | not started |
| Recording | [understand/recording.md](understand/recording.md) | P3 | `recording/` | save dialog, notifications | not started |
| Store checks | [ship/store-checks.md](ship/store-checks.md) | P4 | `release/` | webview, open file at line | not started |
| Security checks | [ship/security-checks.md](ship/security-checks.md) | P4 | `release/SecurityChecks.kt` | webview | not started |
| App size | [ship/app-size.md](ship/app-size.md) | P4 | `release/AppSize.kt` | webview | not started |
| Bundle analysis | [ship/bundle-analysis.md](ship/bundle-analysis.md) | P4 | `bundle/` | webview | not started |
| Translations | [ship/translations.md](ship/translations.md) | P4 | `l10n/` | Diagnostics, webview | not started |
| Screen tour | [ship/screen-tour.md](ship/screen-tour.md) | P4 | `preview/ScreenTour.kt` | webview | not started |
| EAS | [ship/eas.md](ship/eas.md) | P4 | `eas/` | webview | not started |
| Expo health and upgrade | [ship/expo-health-upgrade.md](ship/expo-health-upgrade.md) | P4 | `health/` | Diagnostics on package.json, `vscode.diff` | not started |
| New Architecture | [ship/new-architecture.md](ship/new-architecture.md) | P4 | `health/NewArchitecture.kt` | Diagnostics | not started |
| Push and links | [ship/push-and-links.md](ship/push-and-links.md) | P4 | `settings/PushService.kt` | webview | not started |
| MCP for agents | [agents/mcp.md](agents/mcp.md) | P4 | `mcp/` | MCP server definition | not started |
