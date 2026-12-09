# Debugger

**Phase:** P1 · **Status:** done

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

- [x] **Proxy on connect**: a `CdpProxy` per app connection, announced to the extension.
  - core: `CdpProxy` unchanged; the proxy half of `DebugService`.
  - protocol: `debugger/proxyReady`, `debugger/proxyClosed`, `debugger.openProxy`, `debugger.closeProxy`.
  - extension: keeps the last proxy URL in the extension's state.
  - test: `CdpProxyTest` on `core`; contract test that `debugger/proxyReady` follows a connected fake runtime.
- [x] **Auto-attach**: js-debug attaches when the app connects, once; a reload of the app reattaches without piling
  up sessions.
  - core: none beyond the proxy.
  - protocol: as above.
  - extension: `vscode.debug.startDebugging` with the configuration above; before attaching, stop earlier
    `__docksideProxy` sessions that are still running.
  - test: e2e with `@vscode/test-electron`: run the example app, wait for `vscode.debug.activeDebugSession` named
    "React Native: …".
- [x] **Breakpoints through source maps**: a breakpoint in `examples/expo-app/src/app/index.tsx` stops there; the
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
- [x] **Pause on exceptions, stepping, evaluate**: the debug console evaluates in the paused frame; Step Over/Into/Out;
  caught/uncaught exception breakpoints.
  - core: blackbox pattern filtering keeps the bundle from being skipped as a whole (Expo serves the app from
    `/node_modules/expo-router/entry.bundle`). This does not cover js-debug's `skipFiles`, which js-debug applies
    itself: with `**/node_modules/**` every app source is "Skipped by skipFiles" and pauses are not shown (spike
    verified), so the extension must not put that pattern in the configuration.
  - protocol: none.
  - extension: none.
  - test: manual with `examples/expo-app/src/app/shop/crash.tsx` (throws while rendering).
- [x] **Detach and reattach**: stopping the session closes the proxy and leaves the app running; the app reloading
  or relaunching ends the session and a new one starts.
  - core: proxy closes on `Disconnected`.
  - protocol: `debugger/proxyClosed`.
  - extension: `onDidTerminateDebugSession`; `dockside.attachDebugger` reattaches after a manual stop;
    `dockside.detachDebugger` stops it.
  - test: e2e: reload JS, a new session appears and the old one is gone.
- [x] **Setting toggle**: `dockside.debugger.autoAttach` off means no automatic session; the command still attaches.
  - core: none.
  - protocol: none (the extension decides).
  - extension: read with `getConfiguration("dockside.debugger")`, react to `onDidChangeConfiguration`.
  - test: unit test of the extension's attach decision.
- [x] **Dockside keeps working while paused**: logs, network and the inspector still use the shared connection;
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
- Settled: the daemon decides when to attach, as in the JetBrains plugin: core's `DebugService` keeps a `CdpProxy`
  per app connection and, when `autoAttachDebugger` is on, asks the extension to start js-debug with the reverse
  request `editor.startDebugging` (`{ webSocketUrl, port, title, appRoot }` → `{ sessionId }`). The extension tells
  it when a session ends (`debugger.sessionEnded`), and the daemon stops one with `editor.stopDebugging`. The
  protocol is `debugger.attach`, `debugger.detach`, `debugger.getState`, `debugger.status` (the proxy's recent
  commands and pause count, for diagnosis) and the event `debugger/state` (`{ attached, canAttach }`), in place of
  the `openProxy` / `proxyReady` design above.
- Settled: `settings.update` (`{ settings }`, only the fields given change) carries settings the daemon applies
  without a restart; `dockside.debugger.autoAttach` is the first. Changes to other `dockside.*` settings still ask
  to restart the daemon.
- Settled: a JS reload does not end the session. The app's DevTools connection survives a reload (on both
  platforms), so js-debug stays attached and binds its breakpoints in the new bundle; a relaunch ends the session
  and the reconnected app gets a new one. The acceptance's step 4 is checked that way.
- Settled: no `launch.json` type for now: the session starts on its own, and *Dockside: Attach Debugger* attaches
  after a manual stop.
- Hermes aborts the app (`std::stoull` in `DebuggerDomainAgent::removeBreakpoint`) on a breakpoint id that is not a
  number. The proxy makes up ids (`dockside-unresolved-N`) for `urlRegex` breakpoints it cannot place yet, and
  js-debug removes them later: the proxy now answers `removeBreakpoint` for such ids itself. Found by the device
  check; it affected the JetBrains plugin too.
- Integration runs: a `--disable-extensions` VS Code has no js-debug (it is a built-in extension), so the suite now
  starts VS Code with an empty `--extensions-dir` instead.

## Progress notes

Done on `feature/vscode-debugger`:

- core: `CdpProxy` tries a breakpoint Hermes cannot place (no `locations`) on the next lines, up to 3, answers with
  the first that resolves and removes the others; fills `hitBreakpoints` in `Debugger.paused` from the locations
  its breakpoints resolved to (js-debug then says "Paused on breakpoint"); answers `removeBreakpoint` for ids that
  are not Hermes's. `CdpClient` keeps reading when its raw listener throws. `CdpProxyTest` covers the retry, the
  hit breakpoints and the local `removeBreakpoint`. The JetBrains plugin gets all of it.
- daemon: `DebuggerDomain`, `ClientDebugger` (core's `JsDebugger` through `editor.startDebugging`), and
  `settings.update`.
- extension: `src/debugger/Debugger.ts` (starts and stops the sessions, marks them with `__docksideSession`, the
  `dockside.debuggerAttached` and `dockside.appConnected` contexts), `src/debugger/config.ts` (the attach
  configuration, unit tested), the commands *Dockside: Attach Debugger* and *Dockside: Detach Debugger*.
- Integration check, opt-in on a device: after a relaunch a session "React Native: …" starts on its own; a
  breakpoint on `src/app/shop/[id].tsx:13` stops there when `expoapp://shop/3` opens, reported as a breakpoint, and
  `id` evaluates to `'3'` in the frame; while it is paused the daemon still answers `log.get`, and Step Over stops
  on line 14; with caught exceptions on, opening `expoapp://shop/crash` stops in
  `crash.tsx:7`; stopping the session leaves the app connected, and Attach Debugger starts a new one; after a JS
  reload, a breakpoint on line 12 (the destructuring the spike could not bind) stops on line 12, and one session is
  running; with `dockside.debugger.autoAttach` off, the relaunched app connects and no session starts.
- Acceptance, 2026-12-09: the device check passed on the iPhone 17 simulator and the Android emulator (API 37),
  in the same suite as the Logs check.

Not done: Step Into and Step Out were not checked on their own (Step Over was). js-debug asks for
`Debugger.getPossibleBreakpoints`, which Hermes does not have, to offer step targets; it falls back to plain steps.
Not checked: whether new log entries arrive in the Logs tab while the app is paused (the JavaScript thread is
stopped, so none are logged), only that the daemon keeps answering.
