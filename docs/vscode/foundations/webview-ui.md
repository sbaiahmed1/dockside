# Webview UI kit

**Phase:** P0 · **Status:** in progress (most widgets built with the features; open: a virtualized table, one shared JSON
tree, the bus tests, theme screenshots)

## Goal

All of Dockside's panels are Swing today (`plugin/src/main/kotlin/dev/dockside/ui/`, 39 files, about 8.9k
lines). In VS Code they become webviews. This document sets up one kit that every panel uses: the framework,
the build, the theme, the message bus to the extension, and the shared widgets (tabs, virtualized tables, the
JSON tree, the device canvas, charts). With it, each feature document only describes its own panel.

## JetBrains reference

Shared Swing pieces each feature reuses (all under `plugin/src/main/kotlin/dev/dockside/ui/`):

| Swing piece | What it is | Used by |
|---|---|---|
| `ToolTabs.kt` | lazy tabs in four groups, last group and tab remembered | the tool window |
| `DeviceScreen.kt`, `DevicePanel.kt` | the device frame painted at the panel's size, touch and multitouch, keyboard, toolbar | Device |
| `OverlayPainters.kt` | outlines and boxes drawn over the device (inspector, layout, accessibility, render outlines) | Inspector, Styles, Accessibility, Performance |
| `ColorVision.kt` | colour-vision filters on the device image | Accessibility |
| `JsonTree.kt` | foldable JSON tree in the editor's colours, folds kept between values, Raw view, copy | State, Network, Storage, Components |
| `BodyView.kt` | a request or response body as JSON tree, form fields or highlighted raw text | Network |
| `BoxModelView.kt` | margin, border, padding, size | Styles |
| `FlameGraph.kt` | flame graph with colours by origin, double-click to source | CPU profiler, Timeline |
| `ProcessConsoleTab.kt` | console attached to a process, with links | Metro, Build, Native Logs |
| `ValueEditDialog.kt`, `ResendDialog.kt`, `NetworkRulesDialog.kt` | modal editors | Storage, Network |
| `TimelinePanel.kt`, `PerformancePanel.kt`, `BundlePanel.kt` | time axis, live graphs, treemap | Timeline, Performance, Bundle |

Swing tests that describe expected layouts: `plugin/src/test/kotlin/dev/dockside/ui/JsonTreeTest.kt`,
`DevicePanelRenderTest.kt`, `ToolWindowLayoutRenderTest.kt`, `DebugScreensRenderTest.kt`.

## Core work

None. The kit consumes the protocol ([daemon-protocol.md](daemon-protocol.md)) through the extension, and the
frame socket directly.

## VS Code surface

### Hosting

- **The Dockside panel** (`registerWebviewViewProvider`, webview view `dockside.panel`) in the Secondary Side
  Bar, on the right: the device and the tool groups in one page ([extension-shell.md](extension-shell.md)).
- **More webview panels** for wide tools that want their own tab (flame graph, bundle treemap, bug report
  preview) and for a second device. Not built: everything lives in the one `dockside.panel` view.
- One HTML shell for all of them: the extension writes a page with a nonce, the bundle's script and CSS through
  `webview.asWebviewUri`, and the view's name; the bundle mounts that view.
- `localResourceRoots` limited to the extension's `media/` (built webview assets). Verified with Context7.
- Content Security Policy at the top of `<head>` (verified with Context7: CSP meta tag, `webview.cspSource`):
  `default-src 'none'; script-src 'nonce-…'; style-src ${cspSource}; img-src ${cspSource} data: blob:;
  font-src ${cspSource}; connect-src ws://127.0.0.1:<frame port>`.
- The Dockside panel uses `retainContextWhenHidden`, so the frame socket and the output buffers survive when
  another view is in front or the bar is closed. Its page state (`setState`) holds the divider (one position side
  by side, one stacked), the group and the tabs.

### Framework and build

- **React 19 with TypeScript**, bundled by esbuild into `vscode/media/webview.js` (one bundle, one entry per
  view by code splitting). React is what the users of an RN tool know, and the panels are lists, forms and
  trees.
- Styling with plain CSS on VS Code's theme variables (`var(--vscode-editor-foreground)`,
  `--vscode-list-activeSelectionBackground`, …; verified with Context7). No colours written by hand, so light,
  dark and high contrast themes work.
- Icons: `@vscode/codicons`.
- Ready-made controls (buttons, text fields, dropdowns, tabs) from VSCode Elements (not used in the end: the
  controls are hand-written in `webview/`) (`@vscode-elements/elements`,
  web components that look like VS Code), wrapped for React. The older Webview UI Toolkit is not used (see
  gaps).

### Message bus

- Typed requests and events between webview and extension, on `postMessage`, with the same names as the
  daemon protocol: a webview calls `rpc.request("network.setRules", …)`, the extension forwards it to the
  daemon and returns the answer; events the view subscribed to are forwarded the other way.
- Webview-only messages use the domain `view` (`view.copy`, `view.warn`, `view.writeStyle`, `view.image`, …);
  source links use the `dockside.openSource` command.
- Binary data (frames when the socket is not usable, screenshots, recordings) as `ArrayBuffer`, efficient with
  `engines.vscode` `^1.57.0` (verified with Context7).
- Typed by the generated `Requests` and `Events` maps ([daemon-protocol.md](daemon-protocol.md)).

## Sub-features

- [x] **Shell and build**: HTML shell, CSP with nonce, esbuild for the webview bundle, `asWebviewUri`. One bundle
  for every view (227 KB minified with React); the view's config goes in a JSON script tag.
  - core: none.
  - protocol: none.
  - extension: `vscode/src/views/page.ts` (shell), `vscode/webview/` (React sources).
  - test: a view loads with no CSP violation in the webview developer tools.
- [ ] **Message bus** (built; missing: tests with a fake `postMessage`): typed `request`, `on`, subscriptions, forwarding to the daemon. Done
  (`webview/bus.ts`, `src/views/DocksidePanel.ts`; messages sent before the page announces `ready` are queued);
  its unit tests with a fake `postMessage` are still to write.
  - core: none.
  - protocol: `events.subscribe` / `events.unsubscribe` when a view is shown or hidden.
  - extension: a router per view; requests time out after 30 s with a visible error.
  - test: unit tests with a fake `postMessage` on both sides.
- [ ] **Theme** (built: `webview/styles.css` on `--vscode-*`; missing: Light+, Dark+ and High Contrast screenshot checks): a base stylesheet on `--vscode-*` variables, density matching VS Code's lists.
  - test: screenshots of one panel in Light+, Dark+ and High Contrast.
- [x] **Tabs** (from `ToolTabs.kt`): a group row and a tab row, lazy panels, last group and tabs in page state
  (`webview/ToolTabs.tsx`; `editor.showTab` and `view/showTab` select one).
- [x] **Icons**: VS Code's codicons (`@vscode/codicons`, the font bundled into `media/` by esbuild), so toolbar
  buttons look like VS Code's own (`webview/Toolbar.tsx`).
- [x] **Process output** (Metro, Build): an ANSI renderer (`webview/output/ansi.ts`: SGR colours mapped to
  `--vscode-terminal-ansi*`, 256 and RGB colours, carriage-return redraws, erase line and screen, 10 000 lines
  kept) and a view that follows the end (`webview/output/OutputView.tsx`).
  - test: `test/unit/ansi.test.ts`.
  - test: switching tabs does not rebuild the hidden ones until shown.
- [ ] **Virtualized table** (missing: logs are capped at 5000 entries, no windowing, sort or column resize): sortable, filterable, resizable columns, thousands of rows (logs, network,
  timeline, storage).
  - test: 50 000 log rows scroll smoothly; filter under 50 ms.
- [ ] **JSON tree** (partial: `webview/JsonTree.tsx` folds only; `state/StateTree.tsx` with `src/state/json.ts` has kept folds, "… N more", copy; no shared tree, `JsonTreeTest.kt` cases not ported) (from `JsonTree.kt`): folding kept between values, long lists cut with "show more", Raw
  view, copy value or path, "JSON string" decoding.
  - test: the cases of `JsonTreeTest.kt`, ported.
- [x] **Device canvas** (from `DeviceScreen.kt`; checked by hand in VS Code 1.149 on the iPhone 18 Pro Max
  simulator: stream, tap, Home; frame rate and latency not measured yet): frames from the socket decoded with `createImageBitmap`,
  drawn on a `<canvas>` with rotation; pointer events to touch (Alt/Option while dragging makes a two-finger pinch mirrored around the screen
  centre, as in the plugin),
  keyboard focus, size reported as the viewport; visibility reported for `StreamDemand`.
  - test: frame rate and input latency measured against the JetBrains panel.
- [x] **Overlay layer** (done as DOM/SVG layers: `DeviceView.tsx`, `style/LayoutLayer.tsx`, `design/layer.ts`; no rotation test) (from `OverlayPainters.kt`): a second canvas over the device for outlines, boxes and
  labels, in device coordinates.
  - test: the inspector outline lines up with the element at every rotation.
- [x] **Colour-vision filters** (done: `webview/device/colorVision.ts`, SVG `feColorMatrix` as a CSS filter) (from `ColorVision.kt`): SVG or CSS filters on the device canvas.
- [x] **Body view and box model** (done: `Body` in `network/NetworkView.tsx`, `style/boxModel.ts` + test) (from `BodyView.kt`, `BoxModelView.kt`).
- [x] **Charts** (done per tool: `src/perf/charts.ts`, `flame.ts` + tests, canvases in `PerformanceView.tsx`, `TimelineView.tsx`, `Treemap` in `BundleView.tsx`): live line graphs (FPS, CPU, memory), a time axis with lanes, a flame graph, a treemap. One
  small canvas-based chart module; no large chart library.
  - test: the Performance graphs update at 1 Hz without dropping frames in the device view.
- [x] **Dialogs** (done differently: inline editors such as `RulesEditor`, `showInputBox` / `showQuickPick` for single values; no modals): in-webview modals for multi-field editors (`ValueEditDialog`, `ResendDialog`,
  `NetworkRulesDialog`); `showInputBox` / `showQuickPick` for single values.
- [x] **Open in editor links** (done: `command('dockside.openSource', file, line, column)` from Logs, Crashes,
  Timeline, Performance, New Architecture, App tools and Previews; not in Network).

## Depends on

- [extension-shell.md](extension-shell.md), [daemon-protocol.md](daemon-protocol.md).

## Acceptance

- The Logs and Network panels on `examples/expo-app` follow the current theme, scroll through thousands of
  rows, and open source links in the editor.
- Switching VS Code from a dark to a light theme restyles every open Dockside view at once.

## Gaps, risks, open questions

- Not verified with Context7: `WebviewView` lifecycle (`onDidChangeVisibility`, `retainContextWhenHidden` on
  views), and the deprecation of the Webview UI Toolkit (believed archived; VSCode Elements was found in
  Context7 as a maintained alternative).
- WebSocket from a webview to `127.0.0.1` (the frame socket): **verified** for webview panels and webview views
  with the CSP above ([spike-results.md](spike-results.md), Spike A). `ArrayBuffer` through `postMessage` also verified (arrives as
  an `ArrayBuffer`, 60 fps of full-size frames possible). Still open: how fast a hidden view without
  `retainContextWhenHidden` reconnects.
- React vs a lighter framework (Preact, Svelte): React is the default for familiarity; switch only if bundle
  size or start time of a view is a problem.
- Keyboard input to the simulator from a webview: a focused canvas gets key events, but VS Code keybindings may
  take some keys first (for example Cmd+P). The plugin has the same issue with IDE shortcuts; list which keys
  pass through.
