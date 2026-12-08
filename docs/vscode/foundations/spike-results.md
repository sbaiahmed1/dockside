# VS Code port spikes: results

Two throwaway prototypes that answer the riskiest open questions of the VS Code port before P0 work starts.
Run on 2026-12-08, macOS (Apple silicon), Xcode 27.2, iOS 27.2 simulator (iPhone Air), VS Code 1.149.1 (Electron 43,
Chrome 150) downloaded by `@vscode/test-electron` 3.1.0, bundled js-debug 1.140.1, React Native 0.88.1, Expo SDK 58.

The prototype code is not on this branch: it lives in `spikes/` on the branch `feature/vscode-spikes`, which is
kept as the reference for these numbers (`git switch feature/vscode-spikes` to rerun them). This file is a copy of
`spikes/RESULTS.md` from that branch. There, everything is in `spikes/` (own `package.json`; `node_modules/`, `.vscode-test/` and `logs/` are ignored).
Raw logs of the runs were written to `spikes/logs/` and are not committed.

```sh
cd spikes && npm install            # @vscode/test-electron, ws, jpeg-js
```

---

## Spike A: device frames in a webview

### Question

Can a VS Code webview (an editor panel and a sidebar webview view) open `ws://127.0.0.1:<port>` to a local server
and draw binary JPEG frames at device frame rate? What `Origin` does it send, and what CSP is needed? How does that
compare with relaying the same frames through `webview.postMessage` as `ArrayBuffer`?

### What was built

- `frames-ext/`: a tiny extension.
  - `FrameServer` (extension host, Node `ws`): listens on `127.0.0.1:<random>`, path `/frames/main?key=<random>`,
    logs every upgrade's `Origin` and `User-Agent`, refuses a wrong key, sends one binary message per frame at
    60 fps: a 24-byte header (version, rotation, sequence, width, height, send time as f64 ms) then the JPEG.
    Latest frame wins: a tick is skipped while more than ~1.5 frames are buffered on the socket.
  - Frame sources: synthetic JPEGs pre-encoded with `jpeg-js` at quality 75 (sim-helper's default 0.75), six
    distinct frames cycled, at 1206x2622 and 603x1311; live `dockside-sim-helper --udid` output; and real frames
    captured from sim-helper (`capture-frames.js`, 1260x2736 iPhone Air, app screens) replayed at 60 fps.
  - Transports: `ws` (the webview opens the socket itself) and `postMessage` (the extension host is a `ws` client of
    the same server, as it would be of the daemon, and forwards each message as an `ArrayBuffer`, at most two
    `postMessage` calls in flight, extras dropped).
  - Webview (`media/view.js`): `createImageBitmap(new Blob([jpeg]))`, latest undecoded frame wins, draws the newest
    bitmap on a canvas in `requestAnimationFrame`; measures received / decoded / drawn fps, decode time, send→draw
    latency, CSP violations; posts the result back.
  - CSP of the page: `default-src 'none'; script-src 'nonce-…'; style-src ${cspSource} 'unsafe-inline';
    img-src ${cspSource} data: blob:; connect-src ws://127.0.0.1:<port>`.
- `frames-ext/test/`: `@vscode/test-electron` run; the suite drives the command `spikeFrames.run` for each case
  (10 s each), prints a table and asserts. A negative control runs first with `connect-src 'none'`.

### Rerun

```sh
cd spikes
node frames-ext/test/runTest.js                                   # synthetic only (~2 min)
FRAMES_DIR=$PWD/logs/real-frames node frames-ext/test/runTest.js  # + real frames (capture them first:)
node frames-ext/capture-frames.js <your-sim-udid> logs/real-frames 8   # move the sim screen while it runs
SIM_UDID=<your-sim-udid> node frames-ext/test/runTest.js          # + live sim-helper (needs sim-helper built)
```

### Measurements

Final run (`logs/spike-a-final.log`), 10 s per case, window visible:

| source | size | surface | transport | recv fps | drawn fps | decode ms avg/p95 | send→draw ms p50/p95 | Mbit/s | ext host CPU % |
|---|---|---|---|---|---|---|---|---|---|
| synthetic, `connect-src 'none'` | 603x1311 | panel | ws | 0 | 0 | – | – | 0 | 2.4 |
| synthetic | 1206x2622 | panel | ws | 60 | 60 | 4.9/6.0 | 11/13 | 150 | 3.2 |
| synthetic | 1206x2622 | panel | postMessage | 60 | 60 | 4.8/5.8 | 6/14 | 150 | 14.0 |
| synthetic | 1206x2622 | view | ws | 60 | 60 | 5.1/6.2 | 12/14 | 150 | 3.8 |
| synthetic | 1206x2622 | view | postMessage | 60 | 60 | 4.9/6.0 | 11/14 | 150 | 12.9 |
| synthetic | 603x1311 | panel | ws | 60 | 60 | 3.5/5.6 | 8/10 | 39 | 2.7 |
| synthetic | 603x1311 | panel | postMessage | 60 | 59.9 | 3.1/4.8 | 10/12 | 39 | 9.2 |
| synthetic | 603x1311 | view | ws | 60 | 60 | 3.7/5.5 | 8/11 | 39 | 2.3 |
| synthetic | 603x1311 | view | postMessage | 60 | 59.8 | 3.2/4.9 | 6/14 | 39 | 9.6 |
| real (sim-helper, replayed) | 1260x2736 | panel | ws | 60 | 60 | 4.3/4.9 | 11/13 | 96 | 2.7 |
| real (sim-helper, replayed) | 1260x2736 | panel | postMessage | 60 | 60 | 4.1/4.8 | 8/11 | 96 | 9.1 |
| real (sim-helper, replayed) | 1260x2736 | view | ws | 60 | 60 | 4.2/4.8 | 11/13 | 96 | 1.8 |
| real (sim-helper, replayed) | 1260x2736 | view | postMessage | 60 | 59.9 | 4.0/4.9 | 6/10 | 96 | 9.7 |

- Bytes per frame: real app screens from sim-helper at 1260x2736 ≈ 190–210 KB (≈ 96 Mbit/s at 60 fps); the home
  screen with its photo wallpaper ≈ 467 KB. Synthetic: 312 KB at 1206x2622, 81 KB at 603x1311. `jpeg-js` needs
  49–81 ms per frame to encode, so it is only usable to pre-encode test frames.
- "ext host CPU %" is the extension host process over the run (one core = 100 %). In the `ws` rows it is only the
  test frame server (in the product that is the daemon); the `postMessage` rows add the relay: about 7–10 points of
  a core at 60 fps.
- First run (`logs/spike-a-run1.log`, while an Xcode build ran on the machine): full size drew 49–53 fps with 7–10 ms
  decodes (frames arrived at 60 fps; the webview skipped the extras). Half size stayed at 56–59 fps. Under load,
  half-size frames are the safer default.
- Live sim-helper (`logs/spike-a-run2-simhelper.log`): works through both transports, but sim-helper only emits a
  frame when the screen changes, so a static screen gives 0.1–0.3 fps; that is why real frames were captured and
  replayed for the rate test.
- `Origin` logged by the server for webview connections: `vscode-webview://<id>`, where `<id>` is a random
  base32-like string: the same for every panel created in one VS Code session (each case created a new panel),
  different for the view, and different in every new VS Code session (three runs, three ids). `User-Agent`: `… Code/1.149.1 Chrome/150… Electron/43.8.13 …`. The
  extension host's own `ws` client sends no `Origin`.
- CSP: with `connect-src 'none'` the socket is blocked (`securitypolicyviolation: connect-src blocked
  ws://127.0.0.1:<port>/…`, the server sees no upgrade at all). With `connect-src ws://127.0.0.1:<port>` it opens in
  2–9 ms. No `portMapping` needed.
- `postMessage` with an `ArrayBuffer` arrives as an `ArrayBuffer` (`engines.vscode ^1.90.0`); `postMessage` resolves
  in 0.4–0.8 ms per frame.

### Answer: yes

Both a webview panel and a webview view can open `ws://127.0.0.1:<port>` directly, given
`connect-src ws://127.0.0.1:<port>` in the CSP, and draw device frames at 60 fps (full 1260x2736 and half size) with
~4–5 ms `createImageBitmap` decodes and ~10 ms send→draw. The `postMessage` relay also reaches 60 fps with the same
latency, but costs the extension host about 7–10 % of a core at 60 fps and would block behind any other extension
host work. The direct socket stays the primary path; `postMessage` is a working fallback.

### What this changes in docs/vscode

- `foundations/daemon-protocol.md`, "Frame socket": the Origin check must accept any `vscode-webview://` origin (the
  host part is a random id per webview, unknown to the daemon), together with the key. Reject a missing Origin on
  `/frames/*` (the extension host's own client sends none; it does not need the frame socket). "Gaps": the
  WebSocket question is answered; the fallback is measured.
- `foundations/webview-ui.md`, "Hosting": the CSP line is verified as written; "Gaps": WebSocket to 127.0.0.1 is
  verified.
- `run-debug/device.md`, "Gaps": frame rate and decode cost in a webview are measured; keep the half-size default
  under load; hidden-view behaviour still open.

### Not verified

- Hidden views (`retainContextWhenHidden` off → reconnect time), keyboard input in a focused webview, touch latency
  from the webview to sim-helper, Linux/Windows, a remote (SSH/WSL) window, and the webview renderer's own CPU.
- Android emulator frames (JPEG encoding of RGB888 in the daemon) were not part of this spike.

---

## Spike B: debugger

### Question

Can VS Code's built-in js-debug attach to a Hermes app through a Dockside-style CDP endpoint (`/json/list` +
`ws://127.0.0.1:<port>/devtools/page/<id>`), stop at a breakpoint set in a `.tsx` file, and map it through Metro's
source maps? Which `type`, which options, and which CDP commands does Hermes reject?

### What was built

- Target: `examples/expo-app` built with `npx expo run:ios --port 8090` (prebuild + pods + build ≈ 15 min) on an
  iPhone Air simulator booted for the spike, with its own Metro on port 8090 (the user's Metro on 8081 was not
  touched).
- `debugger-ext/cdp-proxy.js`: a CDP logging proxy between js-debug and Metro's inspector proxy for the Hermes
  target. It serves `/json/list`, `/json/version`, `ws /devtools/page/dockside-app` like `CdpProxy.kt`, logs every
  command, response, error and event to `logs/cdp-<case>.jsonl`, and runs in one of three modes:
  - `raw`: pure pass-through;
  - `dockside-maps-only`: only `sourceMapURL` `sourcePaths=url-server` → `sourcePaths=absolute` (as `CdpProxy.kt`);
  - `dockside`: plus `urlRegex` → exact `url`, call frame `url` filled in, `Runtime/Log/Network/Page.disable`
    answered locally (as `CdpProxy.kt`).
- `debugger-ext/test/`: `@vscode/test-electron` opens `examples/expo-app` in VS Code, registers a
  `DebugAdapterTrackerFactory('*')` that records all DAP traffic (`logs/dap-<case>.jsonl`), sets breakpoints in
  `src/app/shop/[id].tsx` on lines 12 and 13, calls `vscode.debug.startDebugging`, opens `expoapp://shop/<n>` with
  `xcrun simctl openurl` so `ProductScreen` renders, waits for the DAP `stopped` event, then reads `stackTrace`,
  `scopes` and evaluates `typeof id` in the top frame.
- `debugger-ext/tools/hermes-bp-probe.js`: a direct CDP client (no js-debug) to check how Hermes answers
  `setBreakpointByUrl`.

### Rerun

```sh
cd examples/expo-app && npm ci && CI=1 npx expo run:ios --port 8090 --device <your-sim-udid>   # keeps Metro on 8090
# once the deep-link prompt "Open in expo-app?" has been accepted once on that simulator:
cd spikes && CASES=dockside-node,dockside-node-noproxyfix,raw-node,raw-node-override,dockside-node-skipnm,raw-chrome-versionws \
  METRO_PORT=8090 SIM_UDID=<your-sim-udid> node debugger-ext/test/runTest.js
node debugger-ext/tools/hermes-bp-probe.js 8090 <your-sim-udid> 232902 4 expoapp://shop/11
```

(Bundle line numbers in the probe depend on the bundle; take them from `logs/cdp-*.jsonl`.)

### Results

| case | type | proxy | stopped in `[id].tsx`? | notes |
|---|---|---|---|---|
| `raw-chrome` | `chrome` | raw | no, attach fails | js-debug ignores `websocketAddress` for chrome attach; polls `http://<address>:<port>/json/version` (≈100 times), fails with "Could not find any debuggable target" |
| `raw-chrome-versionws` / `dockside-chrome-versionws` | `chrome` | `/json/version` also returns `webSocketDebuggerUrl` | no, hangs | js-debug's first command is `Target.attachToBrowserTarget`; Hermes: `-32601 Unsupported method`; nothing else is sent |
| `raw-node` | `node` | raw | no | attaches and loads 2,140 sources, but as `/[metro-project]/src/…` (url-server paths), so breakpoints stay "Unbound" |
| `raw-node-override` | `node` + `sourceMapPathOverrides {"/[metro-project]/*": "${workspaceFolder}/*"}` | raw | no | sources map to disk, but Metro percent-encodes the route file name (`%5Bid%5D.tsx`), so `[id].tsx` never matches; works only for files without `[`/`]` |
| `dockside-node-skipnm` | `node`, `skipFiles: ["**/node_modules/**"]` | dockside | no | breakpoint binds, but js-debug marks the app's sources "Skipped by skipFiles" (the bundle URL is `/node_modules/expo-router/entry.bundle`) and never reports the pause |
| **`dockside-node-noproxyfix`** | **`node`, `skipFiles: []`** | **maps only** | **yes** | `[id].tsx` line 13 col 17, function `ProductScreen(./shop/[id].tsx)`; scopes Local / Closure / Global; `typeof id` → `'string'` |
| **`dockside-node`** | **`node`, `skipFiles: []`** | **dockside** | **yes** | same as above |

Working configuration (both `dockside-node*` cases):

```ts
vscode.debug.startDebugging(folder, {
  type: "node",                   // resolves to js-debug's pwa-node
  request: "attach",
  name: "React Native: iPhone Air",
  websocketAddress: "ws://127.0.0.1:<proxy>/devtools/page/dockside-app",
  cwd: appRoot,
  sourceMaps: true,
  resolveSourceMapLocations: null,
  skipFiles: [],                  // NOT **/node_modules/**: see above
  enableContentValidation: false,
  timeout: 20000,
});
```

- Time from DAP `attach` to the breakpoint bound (`breakpoint` event, `verified: true`): 0.63 s. The source map is
  9.4 MB (Metro serves it in ~25 ms locally); 222 `scriptParsed` events, 2,140 loaded sources.
- js-debug resolves the breakpoint itself: it first sends `setBreakpointByUrl` with `urlRegex` (Hermes: `-32600 URL
  required; regex unsupported`), then, once the source map is loaded, sends `setBreakpointByUrl` with the exact
  bundle URL and the mapped line/column. The proxy's `urlRegex` rewrite is therefore not needed for js-debug (it
  answers those as pending, which does no harm).
- js-debug's `chrome` type is registered as `pwa-chrome` (the DAP session type is `pwa-chrome`); `node` becomes
  `pwa-node`. In this js-debug only the node attacher reads `websocketAddress` (checked in the bundled
  `extension.js`); the chrome attacher always discovers through `address:port`.
- Origin: Metro / Expo CLI answer the proxy's upstream connection with HTTP 401 unless it sends
  `Origin: http://<metro host:port>`, as `CdpClient.kt` does.

CDP commands js-debug (node attach) sent that Hermes rejected:

| method | Hermes error |
|---|---|
| `NodeWorker.enable` | -32601 Unsupported method |
| `Profiler.enable` | -32601 Unsupported method |
| `Debugger.setAsyncCallStackDepth` | -32601 Unsupported method |
| `Runtime.runIfWaitingForDebugger` | -32601 Unsupported method |
| `Schema.getDomains` | -32601 Unsupported method |
| `Debugger.getPossibleBreakpoints` | -32601 Unsupported method |
| `Debugger.setBreakpointByUrl` with `urlRegex` | -32600 URL required; regex unsupported |
| `Target.attachToBrowserTarget` (chrome attach only) | -32601 Unsupported method |

None of the node-attach errors stops the session. Other commands sent and accepted: `Runtime.enable`,
`Debugger.enable`, `Debugger.setBlackboxPatterns`, `Debugger.setPauseOnExceptions`, `Network.enable`, ~210
`Runtime.evaluate` (js-debug probes) in the first seconds.

Two Hermes behaviours that matter for the product:

1. **Breakpoint on a multi-line generated statement stays unbound.** Line 12 (`const { id } = useLocalSearchParams()`)
   compiles to `var {\n id\n } = (0, _expoRouter.useLocalSearchParams)();`. js-debug maps it correctly to the
   `var {` line (bundle line 232902, column 4), but Hermes answers `locations: []` for that line (also at column 0)
   and never pauses there; the same request two lines lower resolves (`232904:12`) and pauses
   (`hermes-bp-probe.js`). V8 would slide the breakpoint to the next statement; Hermes does not, and js-debug
   cannot ask (`Debugger.getPossibleBreakpoints` is unsupported). In VS Code the line-12 breakpoint shows as
   "Unbound breakpoint" forever.
2. **Pauses have `reason: "other"`, no `hitBreakpoints`, and an empty call frame `url`.** js-debug still maps the
   frame (it uses `scriptId`), but labels the stop "Paused on debugger statement" instead of "breakpoint".

### Answer: partly yes

js-debug can attach to Hermes through the Dockside proxy and stop at a `.tsx` breakpoint mapped through Metro's
source maps, with variables and evaluate working, but only with `type: "node"` (not `chrome`/`pwa-chrome`),
`websocketAddress`, `skipFiles` without `node_modules`, and the proxy's `sourcePaths=absolute` rewrite. Breakpoints on
lines whose generated code begins a multi-line statement do not bind without extra work in the proxy.

### What this changes in docs/vscode

- `run-debug/debugger.md`, "VS Code surface": the attach configuration becomes `type: "node"` with
  `websocketAddress` and `cwd` (no `webRoot`), `skipFiles: []` (or only patterns that cannot match the bundle URL),
  no `sourceMapPathOverrides`. "Sub-features / Breakpoints through source maps": `sourcePaths=absolute` rewrite is
  required (the `/[metro-project]/` override cannot work for Expo Router's `[param].tsx` files); `withExactUrl` is
  not needed for js-debug; add a proxy fix-up for unbound breakpoints (retry `setBreakpointByUrl` on the following
  lines when Hermes returns no location) and set `hitBreakpoints` on pauses. "Gaps": the type, source-map and
  pending-breakpoint questions are answered.
- `run-debug/debugger.md`, "Sub-features / Pause on exceptions": blackbox filtering in the proxy does not cover
  js-debug's `skipFiles`, which is applied by js-debug itself.

### Not verified

- Android emulator; stepping; exception breakpoints; reload/reattach; several debuggers at once (Dockside's own
  connection plus js-debug); the `dockside` proxy mode's local answers to `*.disable` while Dockside also holds the
  connection (the spike proxy owned its own upstream connection).
- A fake browser target in the proxy (answering `Target.*`) to make `chrome` attach work was not tried; `node` works
  without it.
