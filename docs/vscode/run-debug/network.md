# Network

**Phase:** P2 · **Status:** not started

## Goal

A Network view in VS Code lists the app's fetch, XMLHttpRequest and WebSocket traffic like the JetBrains Network
tab: status, method, name, type, size, time and a waterfall; Headers, Payload, Response and Timing for the selected
request; a search box. The developer can throttle the network (profiles and packet loss), mock, fail or hold
requests at a breakpoint, edit and resend a request from the app, and copy it as cURL. Rules are applied again when
the app reconnects. Capture (`NetworkService`), the proxy that throttles and mocks (`NetworkLabService`) and replay
(`RequestReplay`) come from `core`; the Swing table and dialogs become a webview.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/network/NetworkService.kt` (`NetworkRequest` assembled from
  `Network.requestWillBeSent`, `responseReceived`, `dataReceived`, `loadingFinished`, `loadingFailed` and WebSocket
  events, from CDP and from the runtime; `loadBody` via `Network.getResponseBody`; memory budget `MAX_REQUESTS` =
  1000, `MAX_BODY_CHARS` = 32 M characters, `dropBodies`), `network/NetworkLabService.kt` (`Profile` *No throttling*,
  *Fast 4G* 40 ms / 9000 kbit/s, *4G* 100 / 4000, *3G* 300 / 750, *Slow 3G* 400 / 400, *EDGE* 840 / 240, *Offline*;
  loss 0–100 %; `Rule(url contains, method?, action MOCK | FAIL | PAUSE, status, body, contentType, delayMs)`;
  `Paused` + `release(proceed)`; a local `HttpServer` proxy, `adb reverse` of its port on Android, Metro and the
  proxy excluded; `push()` on every `RuntimeBridge.onConnect`), `network/RequestReplay.kt` (`Draft`, `curl`,
  `script` = the app's own `fetch`, `send`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/NetworkPanel.kt` (columns *Status*, *Method*, *Name*, *Type*, *Size*,
  *Time*, *Waterfall*; tabs *Headers* (General, Query String Parameters, response and request headers), *Payload*,
  *Response* (JSON tree or raw), *Timing*; actions *Clear*, *Edit and Resend…*, *Copy as cURL*; search; profile combo;
  loss combo 0 / 5 / 10 / 25 / 50 %; *Mocks & Breakpoints…*; held-request bar with *Continue* / *Fail*),
  `ui/NetworkRulesDialog.kt` (columns *URL contains*, *Method*, *Action*, *Status*, *Body*, *Content type*, *Delay
  ms*), `ui/ResendDialog.kt`.
- runtime-js: `runtime-js/src/network.ts` (`installNetworkInterception` for XHR, fetch and WebSocket;
  `routeThroughProxy`; handlers `netConditions { proxy, exclude }` and `enableNetworkInterception`).
- Tests today: `plugin/src/test/kotlin/dev/dockside/network/NetworkBudgetTest.kt`, `RequestReplayTest.kt`,
  `runtime-js/test/network.test.ts`.

## Core work

- The three services lose `@Service`, `Project` and `thisLogger`; `RequestReplay.send` takes the runtime bridge
  instead of `Project`.
- `NetworkService.changes` (a flow of changed requests or `null` for cleared) becomes a batched `network/changed`
  event carrying request summaries; bodies are fetched on demand.
- `com.sun.net.httpserver.HttpServer` in `NetworkLabService` is in the JDK and stays (check it is in the jlink
  image, see [daemon-packaging](../foundations/daemon-packaging.md)).
- Notifications ("The request was not sent") become `ui/notify` events or request errors.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `network.list` | request | `{}` → `{ requests: RequestSummary[] }` |
| `network.details` | request | `{ id: string }` → `{ request: RequestDetails }` (headers, payload, timing, WebSocket frames) |
| `network.body` | request | `{ id: string }` → `{ body: string \| null, base64: boolean, dropped: boolean }` |
| `network.clear` | request | `{}` → `{}` |
| `network.setProfile` | request | `{ profile: "NONE"\|"FAST_4G"\|"G4"\|"G3"\|"SLOW_3G"\|"EDGE"\|"OFFLINE" }` → `{}` |
| `network.setLoss` | request | `{ percent: number }` → `{}` |
| `network.setRules` | request | `{ rules: Rule[] }` → `{}` |
| `network.release` | request | `{ pausedId: number, proceed: boolean }` → `{}` |
| `network.curl` | request | `{ id: string } \| { draft: Draft }` → `{ command: string }` |
| `network.resend` | request | `{ draft: Draft }` → `{ error: string \| null }` |
| `network/changed` | event | `{ cleared?: true, requests: RequestSummary[] }` (batched) |
| `network/lab` | event | `{ profile, loss, rules: Rule[], paused: { id, method, url, time }[] }` |
| `network/handled` | event | `{ time, method, url, outcome, millis }` |

`RequestSummary` is `{ id, url, name, method, status, statusText, type, mimeType, size, startTime, endTime,
durationMillis, error, isWebSocket, finished }`; `Draft` is `{ method, url, headers: [name, value][], body }`.

## VS Code surface

- Webview view `dockside.network` in the panel area: toolbar (Clear, search, profile select, loss select, *Mocks &
  Breakpoints*), virtualized table with a waterfall column, detail tabs with the JSON tree from the
  [webview kit](../foundations/webview-ui.md), held-request bar with *Continue* / *Fail*.
- Mocks & Breakpoints: an editable table inside the webview (not a modal dialog).
- Edit and Resend: a form in the webview (method, URL, headers as "Name: value" lines, body) prefilled from the
  request.
- Copy as cURL: the webview asks the extension, which calls `vscode.env.clipboard.writeText`.
- Context menu on a row (webview `data-vscode-context` + `contributes.menus["webview/context"]`): *Copy as cURL*,
  *Edit and Resend*, *Copy URL*.
- Commands: `dockside.showNetwork`, `dockside.clearNetwork`, `dockside.setNetworkProfile` (QuickPick).
- Status bar warning item while a profile, loss or rules are active ("$(warning) Slow 3G").

## Sub-features

- [ ] **Capture fetch, XHR and WebSocket**: from CDP Network events and the runtime's interception; WebSocket
  frames sent and received.
  - core: `NetworkService` unchanged; batch changes every 100 ms.
  - protocol: `network.list`, `network/changed`, `network.details`, `network.body`, `network.clear`.
  - extension: table with Status (colour by class), Method, Name, Type, Size, Time, Waterfall; search by URL text
    or method.
  - test: `NetworkBudgetTest`, `runtime-js/test/network.test.ts`; contract test for batching.
- [ ] **Detail tabs**: Headers (General, query parameters, response, request), Payload (JSON tree, form fields or
  raw), Response (JSON tree or highlighted raw; WebSocket messages), Timing bars.
  - core: none.
  - protocol: `network.details`, `network.body`.
  - extension: tabs in the webview; images shown as `<img>` from base64.
  - test: webview unit tests with fixtures.
- [ ] **Throttling and packet loss**: the seven profiles and 0 / 5 / 10 / 25 / 50 % loss; requests go through the
  daemon's proxy while anything is set (Android through `adb reverse`), Metro excluded.
  - core: `NetworkLabService` unchanged.
  - protocol: `network.setProfile`, `network.setLoss`, `network/lab`.
  - extension: selects in the toolbar, status bar warning.
  - test: manual timing as in `docs/plugin-roadmap.md` (Slow 3G 60 KB in about 1.6 s; Offline and 100 % fail).
- [ ] **Mock rules and fail**: by URL text and method; answer with status, body, content type and delay, or fail.
  - core: unchanged.
  - protocol: `network.setRules`, `network/handled`.
  - extension: rules table with add and remove; default new row `/api/`, `MOCK`, 200, `{}`, `application/json`, 0.
  - test: e2e: a mock for the example app's API returns the mocked body (see `examples/expo-app/src/shop/api.ts`).
- [ ] **Request breakpoints**: `PAUSE` rules hold a request until Continue or Fail.
  - core: `Paused`, `release`.
  - protocol: `network/lab.paused`, `network.release`.
  - extension: the held-request bar ("Held at a breakpoint: GET … (+N more)"); also an information message with
    Continue / Fail when the view is hidden.
  - test: manual.
- [ ] **Edit and Resend**: send a captured request again from the app (its own fetch), with method, URL, headers or
  body changed.
  - core: `RequestReplay.draft/send`.
  - protocol: `network.resend`.
  - extension: the form; errors ("The app is not connected. Run it first.") shown inline.
  - test: `RequestReplayTest`; manual.
- [ ] **Copy as cURL**.
  - core: `RequestReplay.curl`.
  - protocol: `network.curl`.
  - extension: clipboard.
  - test: `RequestReplayTest`.
- [ ] **Rules re-applied on reconnect**: profile, loss and rules pushed again (`netConditions`) after every
  reconnect and reload.
  - core: `RuntimeBridge.onConnect { push() }` unchanged.
  - protocol: none.
  - extension: none.
  - test: manual: set Offline, reload JS, requests still fail.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md) (table, JSON tree), [foundations/testing.md](../foundations/testing.md).
- [run.md](run.md), [logs.md](logs.md) (the same runtime connection).

## Acceptance

On `examples/expo-app`, iOS simulator then Android emulator:

1. Run App, open the shop screens: requests from `examples/expo-app/src/shop/api.ts` appear with status, size, time
   and a waterfall bar; selecting one shows headers, payload and response as a JSON tree.
2. Type part of a URL in the search: the table filters.
3. Choose *Slow 3G*: the next requests take visibly longer; *Offline*: they fail; back to *No throttling*.
4. Add a MOCK rule for a shop URL returning a changed JSON: the app shows the mocked data. Change it to PAUSE: the
   held bar appears, Continue lets it through, Fail fails it.
5. *Edit and Resend* a request with a changed header: a new row appears. *Copy as cURL*, paste into a terminal: it
   runs.
6. With a rule set, Reload JS: the rule still applies.

## Gaps, risks, open questions

- Large responses: bodies cross JSON-RPC and `postMessage`; cap what is sent to the webview (show "Large body,
  open in editor" with an untitled document for anything over a few MB).
- Native image loads and requests made by native modules are not captured or throttled (same as JetBrains).
- `webview/context` menus with `data-vscode-context` are assumed from the VS Code API; not yet verified with
  Context7.
