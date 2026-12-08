# Debugger

**Phase:** P1 · **Status:** not started

## Goal

When the app connects, VS Code's own JavaScript debugger (js-debug) attaches to it automatically: breakpoints set
in the TypeScript sources stop the app, the call stack, variables, watch, debug console and step commands work, and
the session ends and comes back with the app. As in WebStorm, the debugger does not open its own connection to
Hermes: it goes through Dockside's `CdpProxy`, which shares the single DevTools connection Dockside already holds
(logs, network, inspector all keep working while paused). Only the IDE side changes: `XDebugger` +
`WipRemoteVmConnection` are replaced by a js-debug attach configuration started with `vscode.debug.startDebugging`.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/debugger/DebugService.kt` (`JsDebuggerSupport`, `AttachedDebugger`,
  auto-attach on `BridgeState.Connected`, detach on `Disconnected`, `attachNow`, `autoAttach` from
  `DocksideSettings.autoAttachDebugger`), `debugger/webstorm/WebStormJsDebuggerSupport.kt` (`XDebugProcessStarter`,
  `WipRemoteVmConnection`, `BrowserChromeDebugProcess`, `RemoteDebuggingFileFinder` with a local parent so Metro's
  absolute source paths resolve, old "React Native: " tabs removed on re-attach).
- CDP: `plugin/src/main/kotlin/dev/dockside/cdp/CdpProxy.kt` (DevTools discovery `/json`, `/json/list`,
  `/json/version` for one page `PAGE_ID`; frontend ids remapped to upstream ids; `Runtime.disable`, `Log.disable`,
  `Network.disable`, `Page.disable` answered locally; `Debugger.setBlackboxPatterns` stripped of patterns that match
  the bundle URL; `Debugger.setBreakpointByUrl` with `urlRegex` turned into an exact `url` of a loaded script,
  because Hermes rejects `urlRegex`), `cdp/MiniWebSocketServer.kt`, `cdp/CdpClient.kt`, `cdp/InspectorTargets.kt`,
  `cdp/Scripts.kt`.
- Runtime: `plugin/src/main/kotlin/dev/dockside/runtime/RuntimeBridge.kt` (`BridgeState`, the target and port).
- Registration: `plugin/src/main/resources/META-INF/dockside-debugger.xml` (optional dependency on the JavaScript
  debugger plugin).
- Settings UI: `plugin/src/main/kotlin/dev/dockside/settings/DocksideConfigurable.kt` ("Attach the JavaScript
  debugger when the app starts").
- Tests today: `plugin/src/test/kotlin/dev/dockside/cdp/CdpProxyTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/runtime/DebuggerIntegrationTest.kt`.

## Core work

- `cdp/**` moves to `core` unchanged (it has no IntelliJ API apart from `logger<CdpProxy>()`).
- `DebugService` splits in two. The core half keeps the proxy lifecycle: on `Connected` it creates a `CdpProxy` and
  announces it; on `Disconnected` it closes it. Attaching the IDE's debugger moves to the extension.
- `JsDebuggerSupport` / `WebStormJsDebuggerSupport` stay in the JetBrains plugin only.
- `autoAttach` reads the `dockside.debugger.autoAttach` setting, sent by the extension.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `debugger.openProxy` | request | `{}` → `{ webSocketUrl: string, port: number, title: string, appUrl: string }` (creates one if none) |
| `debugger.closeProxy` | request | `{}` → `{}` |
| `debugger.status` | request | `{}` → `{ proxy: { webSocketUrl, port } \| null, pausedEvents: number, recentCommands: string[] }` |
| `debugger/proxyReady` | event | `{ webSocketUrl: string, port: number, title: string, deviceName: string \| null, appRoot: string }` |
| `debugger/proxyClosed` | event | `{ reason: "appDisconnected"\|"closed" }` |

## VS Code surface

The extension attaches js-debug to the proxy:

```ts
await vscode.debug.startDebugging(folder, {
  type: "node",                  // not "chrome"/"pwa-chrome": verified in docs/vscode/foundations/spike-results.md (Spike B)
  request: "attach",
  name: `React Native: ${deviceName ?? title}`,
  websocketAddress: proxy.webSocketUrl,   // ws://127.0.0.1:<port>/devtools/page/<PAGE_ID>; read by node attach only
  cwd: appRoot,                  // examples/expo-app, not the repository root
  sourceMaps: true,              // no sourceMapPathOverrides: the proxy rewrites maps to sourcePaths=absolute
  resolveSourceMapLocations: null,
  skipFiles: [],                 // never "**/node_modules/**": it matches the bundle URL (see below)
  smartStep: true,
  enableContentValidation: false,
  __docksideProxy: true,         // marker to find our sessions
}, { suppressDebugToolbar: false });
```

- Auto-attach on `debugger/proxyReady` when `dockside.debugger.autoAttach` is true; stop our session on
  `debugger/proxyClosed`.
- `vscode.debug.onDidTerminateDebugSession` for a session with `__docksideProxy` → `debugger.closeProxy` only when
  the user stopped it (not when the app disconnected).
- Commands: `dockside.attachDebugger` (attach now), `dockside.detachDebugger`.
- Setting: `dockside.debugger.autoAttach` (boolean, default `true`).
- Optional `DebugConfigurationProvider` for `"type": "dockside"` in `launch.json` that resolves to the config above
  (see open questions).

Verified end to end in [spike-results.md](../foundations/spike-results.md) (Spike B: VS Code 1.149.1, js-debug 1.140.1, Expo SDK 58, iOS
simulator): with this configuration js-debug stops at a breakpoint in `src/app/shop/[id].tsx`, shows the `.tsx`
frame, scopes, and evaluates in the frame. The breakpoint binds 0.6 s after attach.

js-debug attach options used above were checked against the js-debug options reference (Context7,
`/microsoft/vscode-js-debug`, `OPTIONS.md`): `websocketAddress` ("Exact websocket address to attach to"),
`webRoot`, `sourceMaps`, `sourceMapPathOverrides`, `resolveSourceMapLocations`, `skipFiles`, `smartStep`,
`enableContentValidation`, `pauseForSourceMap`, `perScriptSourcemaps`, `urlFilter`, `restart` exist for
`chrome: attach`.

## Sub-features

- [ ] **Proxy on connect**: a `CdpProxy` per app connection, announced to the extension.
  - core: `CdpProxy` unchanged; the proxy half of `DebugService`.
  - protocol: `debugger/proxyReady`, `debugger/proxyClosed`, `debugger.openProxy`, `debugger.closeProxy`.
  - extension: keeps the last proxy URL in the extension's state.
  - test: `CdpProxyTest` on `core`; contract test that `debugger/proxyReady` follows a connected fake runtime.
- [ ] **Auto-attach**: js-debug attaches when the app connects, once; a reload of the app reattaches without piling
  up sessions.
  - core: none beyond the proxy.
  - protocol: as above.
  - extension: `vscode.debug.startDebugging` with the configuration above; before attaching, stop earlier
    `__docksideProxy` sessions that are still running.
  - test: e2e with `@vscode/test-electron`: run the example app, wait for `vscode.debug.activeDebugSession` named
    "React Native: …".
- [ ] **Breakpoints through source maps**: a breakpoint in `examples/expo-app/src/app/index.tsx` stops there; the
  paused location shows in the TS file, not the bundle.
  - core: `CdpProxy.withAbsoluteSourcePaths` is required (spike verified). `withExactUrl` is harmless but not needed
    for js-debug: after the source map loads, js-debug sends `setBreakpointByUrl` again with the exact bundle URL.
    New: when Hermes answers `setBreakpointByUrl` with no `locations` (a line that starts a multi-line generated
    statement, e.g. `const { id } = useLocalSearchParams()`), retry on the next few lines and answer with the first
    resolved location; Hermes does not slide breakpoints and does not implement `Debugger.getPossibleBreakpoints`.
    Also fill `hitBreakpoints` on `Debugger.paused` (Hermes leaves it out, so js-debug shows "Paused on debugger
    statement").
  - protocol: none.
  - extension: the attach configuration's source map options (to tune in this step).
  - test: `DebuggerIntegrationTest` adapted to drive js-debug through the CDP proxy; manual on both platforms.
- [ ] **Pause on exceptions, stepping, evaluate**: the debug console evaluates in the paused frame; Step Over/Into/Out;
  caught/uncaught exception breakpoints.
  - core: blackbox pattern filtering keeps the bundle from being skipped as a whole (Expo serves the app from
    `/node_modules/expo-router/entry.bundle`). This does not cover js-debug's `skipFiles`, which js-debug applies
    itself: with `**/node_modules/**` every app source is "Skipped by skipFiles" and pauses are not shown (spike
    verified), so the extension must not put that pattern in the configuration.
  - protocol: none.
  - extension: none.
  - test: manual with `examples/expo-app/src/app/shop/crash.tsx` (throws while rendering).
- [ ] **Detach and reattach**: stopping the session closes the proxy and leaves the app running; the app reloading
  or relaunching ends the session and a new one starts.
  - core: proxy closes on `Disconnected`.
  - protocol: `debugger/proxyClosed`.
  - extension: `onDidTerminateDebugSession`; `dockside.attachDebugger` reattaches after a manual stop;
    `dockside.detachDebugger` stops it.
  - test: e2e: reload JS, a new session appears and the old one is gone.
- [ ] **Setting toggle**: `dockside.debugger.autoAttach` off means no automatic session; the command still attaches.
  - core: none.
  - protocol: none (the extension decides).
  - extension: read with `getConfiguration("dockside.debugger")`, react to `onDidChangeConfiguration`.
  - test: unit test of the extension's attach decision.
- [ ] **Dockside keeps working while paused**: logs, network and the inspector still use the shared connection;
  domains Dockside relies on are not disabled by the debugger.
  - core: `swallowed` set in `CdpProxy` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: paused at a breakpoint, the Logs view still lists earlier entries; after resume, new logs arrive.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`cdp`, `runtime`),
  [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/editor-integration.md](../foundations/editor-integration.md) (debug API),
  [foundations/settings.md](../foundations/settings.md) (`dockside.debugger.autoAttach`),
  [foundations/testing.md](../foundations/testing.md).
- [run.md](run.md) (the app must be launched and connected), [logs.md](logs.md) (shared connection).

## Acceptance

On `examples/expo-app`:

1. iOS simulator, Run App. A debug session "React Native: iPhone …" appears in the Run and Debug view without any
   action; the debug toolbar shows.
2. Set a breakpoint in a press handler in `examples/expo-app/src/app/index.tsx` (or another screen under
   `examples/expo-app/src/app/`), tap the button on the device: VS Code stops on that TS line, variables show, the
   debug console evaluates a local variable, Continue resumes.
3. Enable "Uncaught Exceptions", open `/shop/crash` from the Router (see [router.md](router.md)): the debugger stops
   in `examples/expo-app/src/app/shop/crash.tsx`.
4. Reload JS: the session ends and a new one starts; the breakpoint still hits.
5. Stop the session: the app keeps running, logs still arrive. `Dockside: Attach Debugger` starts it again.
6. Repeat 1–4 on the Android emulator.
7. Set `dockside.debugger.autoAttach` to false, relaunch: no session starts.

## Gaps, risks, open questions

- **Debug type: verified, use `node`** ([spike-results.md](../foundations/spike-results.md), Spike B). `chrome` resolves to js-debug's
  `pwa-chrome`; its attacher ignores `websocketAddress`, discovers through `http://address:port/json/version`, and
  then sends `Target.attachToBrowserTarget`, which Hermes rejects (`-32601`); the session never starts. `node`
  (`pwa-node`) reads `websocketAddress` and works. Hermes rejects, without breaking the session:
  `NodeWorker.enable`, `Profiler.enable`, `Debugger.setAsyncCallStackDepth`, `Runtime.runIfWaitingForDebugger`,
  `Schema.getDomains`, `Debugger.getPossibleBreakpoints`, and `setBreakpointByUrl` with `urlRegex`. Still open:
  whether the minimum supported VS Code's js-debug behaves the same (only 1.140.1 was tried).
- **Source maps: verified.** js-debug loads the map from the `sourceMapURL` in `Debugger.scriptParsed` (Metro,
  9.4 MB for the example app). With React Native's default `sourcePaths=url-server` maps, sources are
  `/[metro-project]/…` and nothing binds; a `sourceMapPathOverrides` for that prefix maps most files but not Expo
  Router's `[param].tsx` routes, which Metro percent-encodes (`%5Bid%5D.tsx`). The proxy's rewrite to
  `sourcePaths=absolute` fixes both; no overrides needed. Ran with `enableContentValidation: false`; the `true`
  case was not tried.
- **Unbound breakpoints on some lines** (found by the spike): a breakpoint on a line that compiles to the start
  of a multi-line statement (destructuring) stays "Unbound breakpoint", because Hermes returns no location there
  and js-debug cannot ask for possible breakpoints. Needs the proxy retry described in Sub-features.
- **Breakpoints before load: verified.** js-debug sends `urlRegex` first (rejected by Hermes, or answered as pending
  by `CdpProxy`), then re-sends with the exact bundle URL once the script's source map is loaded. No replay needed
  in the proxy. Not checked: a JS reload (new scripts) with breakpoints already set.
- Not verified by the spike: Android, stepping, exception breakpoints, reload and reattach, and js-debug sharing the
  app with Dockside's own connection through the real `CdpProxy` (the spike proxy had its own upstream socket; Metro
  reports `supportsMultipleDebuggers: true`). The proxy's upstream socket needs `Origin: http://<metro host:port>`,
  or Metro answers 401 (as `CdpClient.kt` already does).
- **Alternative**: js-debug can share its own CDP connection (`extension.js-debug.requestCDPProxy`, from its
  extension authors guide). That would let js-debug own the connection and Dockside ride on it, the reverse of
  today. Not chosen: Dockside needs the connection whether or not a debugger runs.
- A `launch.json` entry (`"type": "dockside"`, F5 to Run and attach) would need a `DebugConfigurationProvider` and
  `debuggers` contribution; decide in P1 whether it is worth it.
