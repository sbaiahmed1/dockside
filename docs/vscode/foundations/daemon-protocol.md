# Daemon protocol

**Phase:** P0 · **Status:** in progress (every domain is registered; open: the CI check of the generated types and the
`a11y` report comparison). The domain list and example names below were the plan; `protocol/Registry.kt` is the
source of truth.

## Goal

Define how the VS Code extension talks to the daemon that wraps `core`: one control channel for requests and
events, one fast channel for device frames, generated TypeScript types so both sides agree, and a handshake
that refuses a mismatched pair. The JetBrains plugin does not use this protocol: it calls `core` in process.

## JetBrains reference

What the protocol has to carry is what `ui/` reads from the services today:

- State as Kotlin flows: `StateFlow` for current values (for example `DeviceManager.devices`, `.selected`,
  `.session`, `.activity` in `plugin/src/main/kotlin/dev/dockside/device/DeviceManager.kt`;
  `MetroService.state` in `plugin/src/main/kotlin/dev/dockside/project/Metro.kt`; `RuntimeBridge.state` in
  `plugin/src/main/kotlin/dev/dockside/runtime/RuntimeBridge.kt`) and `SharedFlow` for streams
  (`AppBridge.events`, every CDP event from the app).
- Frames: `DeviceSession.frames: StateFlow<Frame?>` (`plugin/src/main/kotlin/dev/dockside/device/Device.kt`),
  sized by `DeviceManager.setViewport` and throttled by `device/StreamDemand.kt` (2 frames a second when no
  window shows the device).
- Frame sources:
  - `sim-helper` writes `[type:u8][length:u32 BE][payload]` on stdout; type 1 is a frame
    (`width:u32`, `height:u32`, JPEG bytes), type 2 a JSON event. It reads one JSON command per line on stdin
    (`touch`, `keypress`, `type`, `key`, `button`, `orientation`, `maxSize`, `quality`).
    See `sim-helper/Sources/HelperCore/Protocol.swift`.
  - Physical Android phones: `screenrecord` H.264 piped through `dockside-sim-helper --decode-h264`
    (`device/android/PhoneScreens.kt`).
  - The Android emulator: gRPC `streamScreenshot` in `RGB888`, at the requested size
    (`device/android/EmulatorGrpcSession.kt`).
- Existing JSON-RPC code to learn from: `McpEndpoint` in
  `plugin/src/main/kotlin/dev/dockside/mcp/DocksideMcpServer.kt` (JSON-RPC 2.0 with kotlinx.serialization,
  a random 24-byte key, Origin check). Existing loopback WebSocket server: `cdp/MiniWebSocketServer.kt` (text
  frames only today).
- The runtime's own channel stays as it is: CDP binding `__dockside` and the loopback socket on 47821
  (`runtime-js/src/bridge.ts`). The extension never talks to the app directly.

## Core work

### Channels

| Channel | Transport | Carries | Direction |
|---|---|---|---|
| Control | JSON-RPC 2.0 over the daemon's stdin and stdout, each message framed with a `Content-Length` header (the same framing as the Language Server Protocol) | requests, responses, events, cancellation | both ways |
| Frames | a WebSocket server of the daemon on `127.0.0.1`, random port, binary messages | device frames | daemon → webview |
| Logs | the daemon's stderr | diagnostics, never protocol | daemon → extension output channel |

stdout carries protocol only. Anything printed to stdout by accident breaks the stream, so `core`'s logger
writes to stderr and the daemon's `main` redirects `System.out` to stderr after taking the real stdout for the
protocol.

### Naming

- Requests: `<domain>.<verb>`, for example `device.list`, `device.select`, `device.touch`, `run.start`,
  `network.setRules`, `style.set`, `a11y.audit`.
- Events (JSON-RPC notifications from the daemon): `<domain>/<event>`, for example `device/list`,
  `device/selected`, `device/status`, `metro/state`, `runtime/state`, `log/entries`, `network/request`,
  `process/output`.
- Requests from the daemon to the extension (reverse direction) all use the domain `editor`. They are listed
  in "Reverse requests" below.
- Domains follow `core`'s services: `daemon`, `project`, `settings`, `device`, `metro`, `run`, `flavor`,
  `runtime`, `debug`, `log`, `nativeLog`, `network`, `crash`, `router`, `deviceSettings`, `push`, `inspector`,
  `components`, `style`, `layout`, `preview`, `a11y`, `design`, `animation`, `timeline`, `perf`, `cpu`,
  `heap`, `renders`, `state`, `storage`, `appTools`, `recording`, `mirror`, `flows`, `release`, `bundle`,
  `l10n`, `eas`, `health`, `mcp`, `process`.

### Flows to messages

- A `StateFlow` becomes a `<domain>.get…` request for the current value and a `<domain>/<name>` event with the
  whole new value on each change (values are small: lists of devices, states).
- A `SharedFlow` becomes an event. High-rate ones are batched every 100 ms (`log/entries`, `network/requests`)
  and sent only while subscribed: `events.subscribe { topics }` and `events.unsubscribe`. A webview that is
  hidden unsubscribes and reads the current list again when shown.
- Large payloads (response bodies, heap snapshots, CPU profiles, bundle maps) never ride on events. Events carry
  ids; the body comes from a request (`network.body { id }`).

### Handshake and versioning

1. The extension starts the daemon with `--stdio`, the app root and the environment
   ([extension-shell.md](extension-shell.md)).
2. Its first request is `daemon.hello`:
   `{ protocol: 1, client: { name: "vscode", version }, root, settings, os }`.
3. The daemon answers `{ protocol: 1, daemonVersion, capabilities: [...], frames: { port, key },
   runtimePort, mcpPort, problems: [...] }`. `capabilities` lists optional features (`ios`, `android`,
   `physicalIphone`, `mcp`) so the extension hides what the machine cannot do. `problems` are the
   `DeviceManager.problems` texts (missing Xcode, missing SDK). The events start once that answer is written;
   requests the client sends after `daemon.hello`, even before its answer arrives, run only once they have, so
   no request finds them not started yet (`RpcConnectionTest` checks the order).
4. A different `protocol` number is fatal: the daemon answers error `-32010` and exits, the extension says
   which side to update. Adding a method, an event or an optional field does not change the number; renaming or
   removing one does.
5. `daemon.shutdown` closes the context (Metro, helpers, sessions) and the process exits. If stdin closes (the
   extension host died), the daemon shuts down the same way.

Extension and daemon ship in the same VSIX ([daemon-packaging.md](daemon-packaging.md)), so a mismatch
only happens in development or with a hand-installed daemon.

### Reverse requests (daemon → extension)

`core` sometimes needs what only the editor knows: text not yet saved, the TypeScript type checker, or a way
to change files that keeps undo and open editors right. In the plugin these are PSI and document calls; in VS
Code the daemon asks the extension. All of them are `editor.*` requests, answered by the extension
([editor-integration.md](editor-integration.md) implements the code-related ones).

| Request | Params → result | Replaces | Used by |
|---|---|---|---|
| `editor.unsavedDocuments` | `{ paths: string[] }` → `{ documents: [{ path, text }] }`, only for documents in `workspace.textDocuments` that are dirty; a path not open or not dirty is left out | `FileDocumentManager.unsavedDocuments` in `l10n/TranslationService.kt` | translations, the MCP tool `rn_translations` |
| `editor.applyEdits` | `{ label, edits: [{ path, range: { start: { line, character }, end }, newText }] }` → `{ applied: boolean }`, all edits in one `WorkspaceEdit` through `workspace.applyEdit` | `WriteCommandAction` in `l10n/TranslationService.kt` and `health/HealthService.kt` | translation edits, upgrades, health fixes |
| `editor.previewCallCount` | `{ path }` → `{ count?: number }` (absent: the file can't be read) | `CodeModel.previewCallCount` (`PsiCodeModel` in the plugin) used by `preview/PreviewService.kt` | component previews |
| `editor.declaredProps` | `{ path, line }` (0-based) → `{ props: [{ name, typeText, optional, defaultText? }] }`: the type checker's text and the default's source text, which the daemon turns into `DeclaredProp` with core's `DeclaredProps.classify` and `literal`, as the plugin does | `CodeModel.declaredProps` (`PsiCodeModel` in the plugin) | component previews (props form) |
| `editor.openLocation` | `{ path, line, column }` → `{}` | `OpenFileDescriptor` in `inspector/InspectorService.kt`, `l10n/TranslationService.kt` | inspector, logs, crashes, CPU profiler |
| `editor.showTab` | `{ tab }` → `{}` | `DeviceWindow.showTab` calls from `crash/`, `health/` | crashes, health |
| `editor.notify` | `{ level, title, text, actions: [{ id, label }] }` → `{ action? }` | `NotificationGroupManager` | crashes, device settings |
| `editor.secret` | `{ key }` → `{ value \| null }` | `PasswordSafe` in `overlay/DesignOverlayService.kt` | design overlay (Figma token) |

Ranges use 0-based lines and UTF-16 characters, as VS Code's `Position` does. `core` code that counts 1-based
lines (`StackFrame.line`) converts at the daemon adapter.

### Errors and cancellation

- Standard JSON-RPC codes for malformed input. Dockside codes in `-32000…-32099`: `-32001` no device
  selected, `-32002` app not connected, `-32003` not available on this platform, `-32004` timed out, `-32010`
  protocol mismatch. `error.data` carries the text the plugin shows today.
- The extension cancels with `$/cancelRequest { id }`; the daemon cancels the coroutine of that request.

### Frame socket

- The daemon listens on `127.0.0.1`, random port. It accepts a connection only with the right `key` query
  parameter (from `daemon.hello`), and only from an `Origin` of a VS Code webview (`vscode-webview://…`). The part
  after `vscode-webview://` is a random id per webview and per VS Code session (spike verified), so the daemon
  checks the scheme only, plus the key; a missing Origin is refused.
- Path `/frames/<slot>`, where `<slot>` is `main` or `mirror` (two devices side by side,
  `DeviceManager.mirror`).
- Each binary message: a 20-byte header, then the JPEG.

  | Bytes | Field |
  |---|---|
  | 0 | format version (1) |
  | 1 | rotation in quarter turns (the `rotation` of `Frame`) |
  | 2–3 | reserved |
  | 4–7 | sequence number, u32 big endian |
  | 8–11 | width, u32 big endian |
  | 12–15 | height, u32 big endian |
  | 16–19 | milliseconds since the session started, u32 big endian |

- iOS simulator and physical Android: the JPEG from `sim-helper` is passed through, not decoded.
- Android emulator: the RGB888 image is encoded to JPEG once in the daemon (a reused `ImageWriter`, quality
  like `sim-helper`'s default), at the size already requested from the emulator (`ImageFormat` width and
  height).
- Latest frame wins: while a frame is still being written to a slow socket, newer frames replace the pending
  one. No queue builds up.
- The webview sends text messages back on the same socket for what must be fast: `{"t":"touch",...}`,
  `{"t":"viewport","w":…,"h":…}`, `{"t":"visible","v":true}`. Visibility feeds `StreamDemand`. Everything else
  goes through the extension.
- `MiniWebSocketServer` needs binary send (opcode 2) for this; it only sends text today.

### Generating the TypeScript types

- Protocol classes live in the `daemon` module as `@Serializable` data classes, plus one registry object that
  lists every method (name, params serializer, result serializer) and every event (name, payload serializer).
- A Gradle task (`:daemon:generateProtocolTypes`) walks the `SerialDescriptor`s of that registry and writes
  `vscode/src/protocol/generated.ts`: one interface per class, a string union per enum, a union on `type` per
  sealed class, `unknown` for `JsonElement`, and two maps, `Requests` (`"device.list": { params; result }`)
  and `Events`. The extension's client is typed by those maps.
- CI runs the task and fails when the file in Git differs.
- `Long` becomes `number`. Values that may pass 2^53 (none known today) must be strings.

## VS Code surface

- A `DaemonClient` class in the extension (see [extension-shell.md](extension-shell.md)) with typed
  `request`, `on` and `handle` (for `editor.*`), built on the extension's own `vscode/src/rpc/connection.ts` (no `vscode-jsonrpc`) over the child process's
  streams.
- A frame client in the webview kit (see [webview-ui.md](webview-ui.md)) that opens the frame socket, decodes
  each JPEG with `createImageBitmap` and draws it on a canvas.

## Sub-features

- [x] **Control transport**: JSON-RPC 2.0 with `Content-Length` framing on stdio.
  - core: none.
  - protocol: a small JSON-RPC server in `daemon` on kotlinx.serialization (no reflection, see
    [daemon-packaging.md](daemon-packaging.md)); stdout taken for the protocol, `System.out` redirected.
  - extension: `vscode/src/rpc/connection.ts` (`RpcConnection`) on the child process.
  - test: a contract test sends malformed input, an unknown method and a cancelled request.
- [x] **Handshake**: `daemon.hello`, capabilities, `daemon.shutdown`, exit on stdin close.
  - core: `DocksideContext` built from the hello parameters.
  - protocol: the methods above and error `-32010`.
  - extension: refuses to continue on mismatch, with a message naming the versions.
  - test: a fake client with `protocol: 2` gets `-32010`; killing the client makes the daemon exit.
- [x] **Method and event registry**: every method the features need, listed in one place (done:
  `Registry.methods/reverse/events`, about 40 domains; `RegistryTest` checks names and that the daemon answers
  every registry method and no other).
  - core: one adapter per service, mapping flows to events.
  - protocol: the registry; each feature document adds its methods to it.
  - extension: none beyond the generated types.
  - test: a test asserts every registry name matches `<domain>.<verb>` or `<domain>/<event>`.
- [x] **Subscriptions and batching** for high-rate events.
  - core: none.
  - protocol: `events.subscribe` / `events.unsubscribe`; 100 ms batches.
  - extension: webviews subscribe on show, unsubscribe on hide.
  - test: 10 000 log lines in a second arrive as at most about 10 messages.
- [x] **Reverse requests** (`editor.*`). Also `editor.spreadsProps` and `editor.storeSecret`, which core's
  `CodeModel` and `SecretStore` need; a client that does not answer one gets core's default (`ClientBindings.kt`).
  - core: `UiRequests`, `Notifier`, `SecretStore` and the unsaved-text reader bound to them in the daemon.
  - protocol: every request in the "Reverse requests" table.
  - extension: handlers using `showTextDocument`, `TextDocument.getText`, `SecretStorage`,
    `showInformationMessage`.
  - test: contract tests for each.
- [x] **Frame socket**: binary WebSocket with key and Origin checks, header as above, latest frame wins.
  Instead of an `EncodedFrame` type, core's `Frame` keeps the simulator's JPEG when `JpegFrames.keepEncoded` is
  set (the daemon sets it, the plugin does not). The viewport is applied again to each new session.
  - core: `Frame.jpeg` ([core-extraction.md](core-extraction.md)); binary send in `MiniWebSocketServer`.
  - protocol: the socket and the input messages.
  - extension: the frame client in the webview kit.
  - test: a test client gets frames with growing sequence numbers; a wrong key or Origin is refused.
- [x] **Android emulator encoding**: RGB888 to JPEG in the daemon. 6 ms for a 600x1300 frame on an Apple
  silicon Mac (`FrameServerTest`); one `FrameEncoder` per socket.
  - core: the encoder, reused per session.
  - protocol: none (same frame format).
  - extension: none.
  - test: measure encode time per frame on the emulator at the panel's usual size; target under 8 ms.
- [ ] **Type generation** and its CI check. The task and a stale-file test (`ProtocolTypesTest`) are done;
  CI runs no tests yet ([build-ci-release.md](build-ci-release.md)). Enums go over the wire in camelCase.
  - core: none.
  - protocol: `:daemon:generateProtocolTypes`.
  - extension: the client typed by `Requests` and `Events`.
  - test: CI fails on a stale `generated.ts`.
- [x] **Command-line modes** (`AuditCommand.kt`; still to do: compare its report with the plugin's on the
  example app): `dockside-daemon a11y <root> --platform ios --out <dir>` with the same
  arguments as the plugin's `dockside-a11y` starter (`plugin/build.gradle.kts`, `runA11yAudit`).
  - core: the headless audit entry point.
  - protocol: none (exit code and files).
  - extension: none.
  - test: the report on `examples/expo-app` matches the plugin's.

## Depends on

- [architecture.md](architecture.md), [core-extraction.md](core-extraction.md).

## Acceptance

- With the daemon started by hand (`dockside-daemon --stdio --root examples/expo-app`) and a small test
  client: `daemon.hello`, then `device.list` lists the iOS simulators and Android emulators, `device.select`
  starts a session, and the frame socket delivers frames from both platforms.
- The device webview shows the simulator at the frame rate the JetBrains panel reaches on the same Mac (compare
  the two side by side).

## Gaps, risks, open questions

- **Frame socket from a webview: verified** ([spike-results.md](spike-results.md), Spike A, VS Code 1.149.1). A webview panel and a
  webview view both open `ws://127.0.0.1:<port>` with `connect-src ws://127.0.0.1:<port>` (blocked with
  `connect-src 'none'`), send `Origin: vscode-webview://<random id>`, and draw 1260x2736 sim-helper JPEGs
  (~200 KB each, ~96 Mbit/s) at 60 fps with ~4–5 ms `createImageBitmap` decodes. The `postMessage` fallback
  (`ArrayBuffer`) also reaches 60 fps with the same latency but costs the extension host ~7–10 % of a core at
  60 fps; keep it as the fallback only.
- The 20-byte header above was not used as is by the spike (it used a 24-byte header with an f64 send time to
  measure latency); the header layout itself is not at risk.
- The client library question is settled: the extension has its own `RpcConnection`.
- `HelloResult.mcpPort` and the `mcp` capability are set when the MCP endpoint started
  ([agents/mcp.md](../agents/mcp.md)); `DaemonTest` checks both.
- Error `-32800` (request cancelled) is used but not listed above; a request before `daemon.hello` gets `-32600`,
  and a protocol mismatch exits with code 3.
- `Content-Length` framing vs one JSON object per line: framing costs a little and survives a stray newline in
  a value; kept for that reason.
- Touch latency through a WebSocket text message plus the daemon plus `sim-helper`'s stdin should match the
  plugin (one process hop more). Measure before P1 ends.
- Two VS Code windows on the same app start two daemons that both want to drive the same simulator. The plugin
  has the same situation with two IDE windows; the behaviour must be at least as good.
