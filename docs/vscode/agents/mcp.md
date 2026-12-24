# MCP for agents

**Phase:** P4 · **Status:** done

## Goal

Agents outside the editor (Claude Code, Claude Desktop, any MCP client) use Dockside's tools while the project
is open in VS Code exactly as they do with WebStorm: `dockside-mcp` (`packages/mcp`) finds the running Dockside
through `~/.dockside/instances/<pid>.json` and calls its loopback MCP endpoint, with no change to the package's
protocol. The daemon hosts that endpoint and writes the instance file with `ide: "vscode"`. A **Connect an AI Agent to
Dockside** command adds `dockside-mcp` to Claude Code or Claude Desktop, as the JetBrains settings page does.
In addition, VS Code's own chat (agent mode) gets the same tools through an MCP server definition provider
pointing at the daemon's endpoint, which replaces the JetBrains `mcpServer.mcpToolset` integration.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/DocksideMcpServer.kt` (`McpEndpoint`: Streamable HTTP answered
  with plain JSON; `initialize` names a session in `Mcp-Session-Id` and clients may send it back (`dockside-mcp` sends one
  of its own), only so that tools can tell agents apart; `POST` only (405 with `Allow: POST`); `Origin` must be loopback (403); `Authorization:
  Bearer <token>` (401); methods `initialize` (versions `2024-11-05`, `2025-03-26`, `2025-06-18`; capability
  `tools`; `serverInfo` `dockside`; `instructions` from `DocksideTools.INSTRUCTIONS`), `ping`, `tools/list` (each tool
  with `annotations` (`readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`) and, for the nine that
  see and drive the device, `_meta` `anthropic/alwaysLoad`, from `DocksideTools.HINTS`; the IDE toolset carries the same hints
  as `@McpToolHints`), `tools/call` (project from `X-Dockside-Project`, the
  innermost open project containing it, else the only one; image content as JPEG ≤ 1280 px, then text;
  `isError`); notifications answered 202. `McpHttp` on `127.0.0.1`, preferred port 47822 else any free port,
  path `/mcp`, 4 MiB request limit. `DocksideMcpServer` application service: 24-byte random token, instance file
  `~/.dockside/instances/<pid>.json` with `pid`, `port`, `token`, `protocol`, `version`, `ide`, `projects[{name,
  path}]`, written atomically with mode 600 in a 700 folder, rewritten when projects open or close, deleted on
  dispose and by a shutdown hook)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt` (`PROTOCOL = 1`, `DocksideTool`, `ToolArgs`,
  `ToolError`, 24 tools: devices, screenshot, input, run, flavours, reload, logs, network, inspect, route,
  navigate, appearance, evaluate, accessibility audit, release checks, translations, …),
  `plugin/src/main/kotlin/dev/dockside/mcp/DebugTools.kt` (26 tools: previews, components, state, storage,
  SQLite, crashes, native logs, network conditions / mocks / resend / release, push, record, device settings,
  performance, app tools and panels, …)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/DocksideMcpToolset.kt` (the same tools in JetBrains' own MCP
  server, registered as `<mcpServer.mcpToolset>` in `plugin/src/main/resources/META-INF/dockside-mcp.xml`,
  optional dependency on `com.intellij.mcpServer` in `plugin.xml`)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/ClaudeSetup.kt` (`node(project)` through the project's Node,
  `launch` (an installed `dockside-mcp` on PATH, else `npx -y dockside-mcp`, with a PATH for GUI-started
  clients), `claudeCodeCommand` = `claude mcp add --scope user dockside -- …`, `claudeCli` lookup,
  `addToClaudeCode` (remove then add, 60 s timeout), `claudeDesktopConfig`
  (`~/Library/Application Support/Claude/claude_desktop_config.json`), `withDockside` (keeps other servers,
  `env.PATH`), `addToClaudeDesktop` (writes a `.bak`))
- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/ConnectClaudeAction.kt` (Tools menu action
  `Dockside.ConnectClaude` in `plugin.xml`, opens the settings page), buttons "Add to Claude Code" / "Add to
  Claude Desktop" in `plugin/src/main/kotlin/dev/dockside/settings/DocksideConfigurable.kt`
- Package: `packages/mcp/src/instances.ts` (`Instance` fields read: `pid`, `port`, `token`, `protocol`,
  `version`, `ide?`, `projects`; dead pids skipped; `choose` by folder), `packages/mcp/src/bridge.ts` (POST to
  `http://127.0.0.1:<port>/mcp` with `Authorization` and `X-Dockside-Project`), `packages/mcp/src/index.ts`,
  `packages/mcp/tools.json` (tool snapshot for when no IDE runs), `packages/mcp/README.md`
- Tests: `plugin/src/test/kotlin/dev/dockside/mcp/McpEndpointTest.kt`, `plugin/src/test/kotlin/dev/dockside/mcp/DocksideToolsTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/mcp/ClaudeSetupTest.kt`, `packages/mcp/test/bridge.test.ts`

## The screen after an action

- `core/src/main/kotlin/dev/dockside/screen/ScreenReader.kt` reads the platform's accessibility tree
  (`NativeAccessibility.read`: the sim-helper's `--accessibility`, or the dumper on Android; 0.1 to 0.2 s a read), so it
  covers any app, native views and system alerts, and needs no connection to the app. `ScreenText` writes one element a
  line with the point to tap; iOS's on-screen keyboard is one line.
- Android lets one program at a time read the screen this way. Dockside takes the connection for the moment of a read. Argent's
  helper keeps it, so it is stopped when it is in the way; Argent starts it again when it needs it. A test that runs (Maestro,
  Espresso) is left alone, and `rn_screen` says which one it is.
- `rn_screen` returns all of it. `rn_tap`, `rn_swipe`, `rn_type_text`, `rn_press_key`, `rn_press_button`, `rn_rotate` and
  `rn_navigate` answer with it too (`screen: false` leaves it out), once two reads in a row are the same, within 2.5 s.
  A screen still as it was before the action is looked at for 0.8 s, since a change may start late.
- `ScreenMemory` keeps the last whole screen each session was sent. The next answer is one line when nothing changed, or
  the changed lines when at most 60 % did, always against that numbered whole screen. The whole screen is sent again
  after three such answers, five minutes, or on another device. A client without a session always gets it whole.
- `rn_alert` (`screen/Alerts.kt`) reads the alert that is open and presses a button by its label. On Android an alert is a
  window smaller than the screen that ends with its buttons. iOS does not tell, so it is known by its exact shape: only texts
  and, under them, a centred column or row of buttons, 288 points wide (334 with an accessibility text size, 270 before iOS 26). `accept` and `dismiss` work where the button's identifier says which it is
  (`permission_deny_button`, `kTCCService…-deny-button`, `button1` and `button2` of an Android alert with two) or there is
  only one; labels are in the device's language,
  and iOS's location question has no identifiers, so there the label is needed.
- `rn_type_text` with `clear` empties the focused field first: Cmd+A and Backspace on a simulator, Ctrl+A and Delete on Android
  (over adb, since the emulator's API cannot hold a key; Android 11 and older delete from the end, up to 300 characters).
  `rn_press_key` takes `times`.
- `rn_run_app` takes `arguments` (`project/LaunchArguments.kt`), kept by every restart until the next run. iOS gets `-name value`,
  which React Native's `Settings.get("name")` reads as well, always as a text; Android gets typed extras of the intent, which JavaScript reads only
  through a native module (such as `react-native-launch-arguments`). A native build starts the app once without them, which
  neither Expo's nor React Native's CLI can be told not to do; the tool says so, and that `rn_clear_app_data` gives a first start with them. In a recorded test they are Maestro's `launchApp: arguments:`.
- `rn_phone` sends the Android emulator a text or a call through its gRPC API (`DeviceSession.phone`). A simulator has no phone, and
  a phone gets only real ones. It is not listed: `rn_more_tools` describes it.
- `rn_tap` can hold (`hold_ms`) and take its picture while the finger is down. It always lifts the finger: one left down would
  be in the way of whatever touches the device next. Over adb a press is sent once it is over, so there is no picture there.
- `rn_clear_app_data` (`project/AppData.kt`) quits the app, empties its data and starts it again. On Android that is `pm clear`,
  which resets its permissions; starting it grants one again, for the local network, without which Android 17 keeps it from the
  bundler. On a simulator it empties `Documents`, `Library` and `tmp` of the
  app's data container (not app groups, which other apps may share). The keychain stays unless asked, since `simctl` can
  only reset that of the whole simulator. Not for a physical iPhone, which has no such command.
- In `rn_sequence` the next step runs once the screen settles, within 1 s, instead of after a fixed 300 ms (`wait_ms` sets
  a fixed pause). Steps that only read are not waited for, and two taps at the same point are 80 ms apart, a double tap.
- `core/…/mcp/WaitTools.kt` waits so that an agent does not take one screenshot after another. A wait that ends without
  what it waited for is an error that says what was there instead; in `rn_sequence` it stops the steps after it.
  - `rn_await_element` (`screen/ElementWait.kt`): by text, test ID or role; visible, hidden, exists (also outside the
    screen) or holding a text. A `hidden` that was never visible says so, since a misspelt text is hidden too.
  - `rn_await_idle`: the screen stayed the same, labels and values too, for 0.6 s.
  - `rn_await_request` (`network/RequestWait.kt`): a request by URL or GraphQL operation, method, status (`201`, `4xx`) or
    body, answered; or, with `absent`, that none is sent. Requests sent up to 3 s before the call count (`since_ms`), so
    it can follow the tap that sends one. The app's first requests, before Dockside is connected, are not seen.
- `core/src/main/kotlin/dev/dockside/secrets/Secrets.kt` fills `{{secret:NAME}}` in `rn_type_text` and in the clipboard
  setting, and hides values in every tool's answers and errors, in the bug report `rn_timeline` saves and in the call log:
  as they are, in JSON, in URLs and forms, in Base64, and as a phone's keyboard rewrites them (curly quotes, capitals).
  The files are read again on each call, so a new secret needs no restart.
- `core/src/main/kotlin/dev/dockside/device/DeviceLeases.kt`: an agent holds the selected device while a tool that is not
  read-only runs (`rn_translations` aside, which only edits files), and for 60 s after. Each program keeps what its own
  agents hold in memory, and tells the others in a file per device in `~/.dockside/leases`, under one lock, since both
  editors can show the same device. Each program has its own entry there; one that has ended (its pid and start time)
  counts no more, and a file that cannot be written is tried again. `rn_select_device` takes the old and the new device in
  one step, and frees the old one once the new one shows; a sequence it is a step of goes on with the new one. Agents are
  told apart by their session, and named by `clientInfo` (`dockside-mcp` passes it on in `X-Dockside-Client`); those
  without a session count as one.
- The app's logs and requests are recorded from an agent's first call on, also when no panel shows them yet.
- `rn_screen_compare` (`screen/ScreenPictures.kt`) keeps pictures of screens in `.dockside/screens/<device>/<name>.png` and
  outlines what changed since. Two pictures 0.7 s apart tell what moves by itself; it is left out, as is the status bar when no more
  changed there than a clock and a battery do. Simulators and emulators share pictures by their name, a phone has its own. What
  moved when the picture was saved is kept as `moving/<name>.png`. It takes the device like a tap does, since another agent's tap would look like something that moves.
  `screen/TextChanges.kt` names the texts that changed, moved, were resized, appeared or went, from the platform's element
  list saved as `texts/<name>.json`, and those that only look different (same text and place, other pixels). It recognizes
  no text in the pixels, it only sees whether those of a known text changed: it says nothing of a text inside an image, nor
  which colour or font changed. Previews and the screen tour keep their own.
- `core/…/mcp/FlowTools.kt` records and plays Maestro flows. `rn_flow_record` plays steps through `testing/FlowPlayer.kt`, keeps
  those that pass in `FlowRecorder.draft` (apart from what a person records) and saves them; `rn_flow_run` plays a file.
- Input tools fail on a device that is shown view only, instead of answering "Tapped".

## Core work

`McpEndpoint`, `McpHttp`, `DocksideTools`, `DebugTools` and `ClaudeSetup` move to `core`. Changes:

- `Project` in tools and `chooseProject` → `DocksideContext`; the daemon serves one React Native root per VS Code
  window, so `projects()` lists that one context.
- `McpHost` in `core` (`core/src/main/kotlin/dev/dockside/core/mcp/McpHost.kt`): token, `McpHttp` on the
  preferred port 47822 else any free port, instance file writer with `ide` and version injected, shutdown hook
  that deletes the file. The daemon starts it on `hello` with `ide` = `"vscode"` and the daemon version, and
  stops it on exit. The plugin's `DocksideMcpServer` keeps its own copy for now (see Settled).
- `ClaudeSetup`: `EnvironmentUtil` → core shell environment reader; `CapturingProcessHandler` +
  `GeneralCommandLine` → core process runner; `RnProjectDetector`/`NodeCommands` are core after extraction.
- `DocksideMcpToolset` stays JetBrains-only (no VS Code counterpart needed).
- Tools with UI side effects need no new events: they go through the core flows that `DeviceDomain` and
  `InspectorDomain` already forward (`device/selected`, `inspector/mode`, `inspector/shown`).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `mcp.info` | request | `{}` → `{ url: "http://127.0.0.1:<port>/mcp", token, protocol: 1, version, instanceFile }` |
| `mcp.launch` | request | `{}` → `{ command, args: string[], path, display, claudeCode }` (the `dockside-mcp` launch line and the `claude mcp add …` command) |
| `mcp.addToClaudeCode` | request | `{}` → `{ ok: boolean, message }` (message includes the manual command when `claude` is not found) |
| `mcp.addToClaudeDesktop` | request | `{}` → `{ ok: boolean, message }` |
| `mcp.agents` | request | `{}` → `{ agents: [{ id, label, config }] }` (the other agents this Mac has, and the file each reads) |
| `mcp.addToAgent` | request | `{ id }` → `{ ok: boolean, message }` |

Instance file written by the daemon (unchanged schema, so `readInstances` accepts it):

```json
{ "pid": 12345, "port": 47822, "token": "…48 hex…", "protocol": 1, "version": "x.y.z", "ide": "vscode",
  "projects": [{ "name": "expo-app", "path": "/…/examples/expo-app" }] }
```

## VS Code surface

- Command `dockside.connectClaude` ("Connect an AI Agent to Dockside…"): QuickPick with "Add to Claude Code", "Add to
  Claude Desktop", the agents `mcp.agents` finds on this Mac (Cursor, Codex, GitHub Copilot), "Copy the Claude Code command"; result shown with `showInformationMessage` /
  `showErrorMessage`.
- MCP server definition provider: `contributes.mcpServerDefinitionProviders: [{ "id": "dockside.mcp", "label":
  "Dockside" }]` and `vscode.lm.registerMcpServerDefinitionProvider("dockside.mcp", provider)` at activation.
  `provideMcpServerDefinitions` returns one `new vscode.McpHttpServerDefinition("Dockside", Uri.parse(url),
  { Authorization: "Bearer " + token, "X-Dockside-Project": folderPath }, version)` once the daemon is up
  (empty list before); `onDidChangeMcpServerDefinitions` fires when the daemon starts, stops or fails and when
  the setting changes. `resolveMcpServerDefinition` waits up to 120 s for a starting daemon.
- Setting: `dockside.mcp.provideToVsCodeChat` (boolean, default `true`) to turn the provider off.
- Status bar: none.

## Sub-features

- [x] **Endpoint in the daemon** (done: `McpHost` started on `hello`, `mcp.info`; `DaemonTest` covers key, 401, 403, `tools/list`, `tools/call`): Streamable HTTP, plain JSON, token, loopback, Origin check.
  - core: `McpEndpoint`, `McpHttp` unchanged; `McpHost` starts them.
  - protocol: `mcp.info`.
  - extension: none beyond reading `mcp.info`.
  - test: `McpHostTest` in `core`; a daemon contract test posts `initialize`, `tools/list`,
    `tools/call rn_list_devices` with and without the token (401) and with a web Origin (403).
- [x] **Instance file with `ide: "vscode"`** (done: `<daemon pid>.json` under `--instances-dir`, default `~/.dockside/instances`).
  - core: `McpHost` writer (`writePrivately`: 700 folder, 600 file, atomic rename), deleted on exit.
  - protocol: none (one root per daemon).
  - extension: none.
  - test: core unit test of the JSON and permissions; `packages/mcp/test/bridge.test.ts` gets a case reading a
    `vscode` instance; manual: kill the daemon with `kill -9`, `dockside_status` reports not running.
- [x] **All 50 tools from VS Code** (done: daemon `tools/list` equals `packages/mcp/tools.json`): same names, descriptions and schemas as `packages/mcp/tools.json`.
  - core: `DocksideTools.all` + `DebugTools.all` on `DocksideContext`.
  - protocol: tools run inside the daemon; UI-facing ones use the existing device and inspector events.
  - extension: none new.
  - test: the argument and snapshot parts of `DocksideToolsTest` moved to `core`; a generated check that `tools/list` from the daemon equals
    `packages/mcp/tools.json` for protocol 1.
- [x] **`dockside-mcp` unchanged** (done: protocol unchanged; hand test over stdio from `examples/expo-app`): finds the VS Code daemon and picks the project by folder.
  - core: none.
  - protocol: none (HTTP endpoint).
  - extension: none.
  - test: end-to-end: start VS Code with `examples/expo-app`, run `npx dockside-mcp` from that folder with an
    MCP client, call `dockside_status` (says "Connected to VS Code …") and `rn_screenshot`.
- [x] **Wording that names WebStorm** (done: `editorName`, `NOT_RUNNING`, instructions, update hints, README; one tool description): messages and docs say "WebStorm or VS Code".
  - core: tool descriptions that mention "the Dockside tool window" say "the Dockside view" neutrally.
  - protocol: none.
  - extension: none.
  - test: `packages/mcp` changes (`NOT_RUNNING` and the "Several projects are open in WebStorm" message in
    `packages/mcp/src/instances.ts`, the server instructions and update hints in `packages/mcp/src/bridge.ts`,
    `packages/mcp/README.md`) released as a `fix(mcp)` commit; `tools.json` regenerated if descriptions change
    (protocol stays 1).
- [x] **Connect an AI Agent to Dockside** (done: `dockside.connectClaude`; Desktop config path for macOS, Windows, Linux): add to Claude Code and Claude Desktop.
  - core: `ClaudeSetup` (Node from the project, installed `dockside-mcp` or `npx -y dockside-mcp`, `claude`
    lookup, remove-then-add, Desktop config merge with `.bak`).
  - protocol: `mcp.launch`, `mcp.addToClaudeCode`, `mcp.addToClaudeDesktop`.
  - extension: `dockside.connectClaude` QuickPick; "Copy the Claude Code command" uses `env.clipboard.writeText`
    with `display()` of `claudeCodeCommand`.
  - test: `ClaudeSetupTest` in `core`; extension unit test of the QuickPick flow with a stubbed daemon.
- [x] **VS Code chat (agent mode) gets the tools** (done: provider registered; agent-mode run blocked by Copilot sign-in, see Acceptance results): MCP server definition provider.
  - core: none (same endpoint).
  - protocol: `mcp.info`.
  - extension: provider as described in VS Code surface; one definition per window; version string = daemon
    version + protocol so VS Code offers to refresh tools after an update.
  - test: `@vscode/test-electron` test that the provider returns a definition with the daemon URL and both
    headers; manual check in agent mode: ask for a screenshot of the device.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`mcp/` and every service the tools call)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [foundations/daemon-packaging.md](../foundations/daemon-packaging.md)
  (the daemon process owns the endpoint and the shutdown hook)
- [foundations/extension-shell.md](../foundations/extension-shell.md) (daemon lifecycle, workspace folders, activation)
- [foundations/settings.md](../foundations/settings.md), [foundations/testing.md](../foundations/testing.md)
- Every feature whose tools are exposed: [run-debug/device.md](../run-debug/device.md), [run-debug/run.md](../run-debug/run.md),
  [run-debug/logs.md](../run-debug/logs.md), [run-debug/network.md](../run-debug/network.md),
  [inspect/element-inspector.md](../inspect/element-inspector.md), [inspect/components-tree.md](../inspect/components-tree.md),
  [inspect/component-previews.md](../inspect/component-previews.md), [inspect/accessibility.md](../inspect/accessibility.md),
  and the `understand/` and `ship/` documents

## Acceptance

With `examples/expo-app` open in VS Code, the app running on the iOS simulator, then on the Android emulator:

1. `~/.dockside/instances/<daemon pid>.json` exists, mode 600, with `"ide": "vscode"` and the project path.
2. Run **Connect an AI Agent to Dockside… → Add to Claude Code**. In a terminal in `examples/expo-app`, start Claude
   Code and ask for a screenshot: `rn_screenshot` returns the device picture. `dockside_status` names vscode.
3. Ask Claude to tap a tab and read the logs: `rn_tap`, `rn_logs` work.
4. With WebStorm also open on another project, the agent in `examples/expo-app` still reaches VS Code (the
   daemon took another port).
5. In VS Code chat, agent mode lists the Dockside tools; "take a screenshot of the device" works.
6. Close VS Code: the instance file is gone; `dockside_status` says Dockside isn't running.

## Settled during the work

- No `workspace.setFolders`, `mcp/changed` or `mcp/toolCalled`: a daemon serves one root, the endpoint never
  restarts while the daemon lives, and the provider refreshes its definition on daemon state changes. Tool-call
  activity in the status bar was left out.
- No new UI events for tools: `rn_select_device`, `rn_inspect_mode` and `rn_inspect_at` go through the core
  flows that `DeviceDomain` and `InspectorDomain` already forward.
- The plugin's `DocksideMcpServer` was not moved onto `McpHost` yet: plugin tests can't run while WebStorm is in
  use here. The two write the same instance file schema.
- The argument and `tools.json` snapshot tests moved to `core`; the plugin keeps the toolset parity test.
- `mcp.launch` also returns `claudeCode`, the full `claude mcp add --scope user dockside -- …` line, which the
  extension copies.
- `ClaudeSetup.claudeDesktopConfig` covers macOS, Windows (`%APPDATA%\Claude`) and Linux (`~/.config/Claude`).
- The instances folder and the preferred port are daemon options (`--instances-dir`, `mcpPort`), so tests never
  write to `~/.dockside` and use port 0.
- `dockside_status` and `dockside-mcp` messages name "VS Code" for `ide: "vscode"` and strip the version from
  JetBrains IDE names.
- When the same folder is open in WebStorm and VS Code, `choose` takes the first instance file in folder order.

## Acceptance results

Hand test on VS Code 1.149.1 with `examples/expo-app`, iPhone 17 simulator (iOS 27.2), WebStorm open on another
project. The Android run was not repeated: the endpoint and tools don't depend on the platform, and the tools
are covered by their own features' Android runs.

1. Passed. `~/.dockside/instances/<daemon pid>.json`, mode 600 in a 700 folder, `"ide": "vscode"`, version
   0.3.0, the project path. Port 56841, because WebStorm held 47822.
2. Passed, with the add step replaced by **Copy the Claude Code command** (it shows "Copied: claude mcp add
   --scope user dockside -- …/npx -y dockside-mcp"). "Add to Claude Code" and "Add to Claude Desktop" were not
   run, to leave the real Claude config alone; they are covered by `ClaudeSetupTest` and the unit test. The
   local `dockside-mcp` build over stdio from `examples/expo-app`: `tools/list` 51 tools (50 plus
   `dockside_status`), `dockside_status` "Connected to VS Code (Dockside 0.3.0, protocol 1)", `rn_screenshot`
   returned the device picture.
3. Passed. `rn_tap` on the Explore tab moved the route to `/explore`; `rn_logs` returned the app's logs.
4. Passed. WebStorm on another project held 47822; the agent in `examples/expo-app` reached VS Code on 56841.
5. Partly run. **MCP: List Servers** lists "Dockside" from the provider. Starting it failed in VS Code itself:
   "Cannot start an MCP server before the session runtime has been created. Send a message first." Chat needs
   a Copilot sign-in, which the test profile doesn't have, so the agent-mode screenshot was not tried. The
   integration test checks the definition (URL, headers) and that `tools/list` answers 200 with those headers.
6. Passed. After closing VS Code the instance file was gone, the daemon exited and ports 8081 and 56841 were
   free. `dockside_status` then reports the other open instance (WebStorm), not "not running", because one was
   open; with none open it says Dockside isn't running (`bridge.test.ts`).

Automated: core `dev.dockside.mcp.*` and `dev.dockside.core.mcp.*` tests, daemon tests 71/0, vitest 229/0,
`packages/mcp` 13/13, integration check "offers Dockside to agents" passed.

## Gaps, risks, open questions

- Verified with Context7 (VS Code API reference): `contributes.mcpServerDefinitionProviders`,
  `vscode.lm.registerMcpServerDefinitionProvider`, `McpServerDefinitionProvider` (`onDidChangeMcpServerDefinitions`,
  `provideMcpServerDefinitions`, `resolveMcpServerDefinition`), `McpHttpServerDefinition(label, uri, headers?,
  version?)` with headers sent only to the server's origin, and `McpStdioServerDefinition(label, command, args?,
  env?, version?)`. A changed `version` makes VS Code offer to refresh the tools. They are in `@types/vscode` 1.106, which
  matches `engines.vscode` `^1.106.0`.
- Still not verified: that VS Code's Streamable HTTP client accepts plain `application/json` replies without an
  `Mcp-Session-Id` and a 405 on `GET` (both allowed by the MCP spec), and what `Origin` it sends (the endpoint
  answers 403 to a non-loopback origin). VS Code would not start the server without a signed-in chat session. If either fails, return a `McpStdioServerDefinition`
  running `dockside-mcp` instead (with `DOCKSIDE_PROJECT` set), or relax the checks for a VS Code-only token.
- VS Code forks (Cursor, Windsurf) may lack the provider API; they still get the tools through `dockside-mcp`.
- Instance files of dead processes (a crashed IDE) stay in `~/.dockside/instances`; `dockside-mcp` skips them.
- One daemon per VS Code window: several windows give several instance files; `choose` already picks by folder.
- The endpoint runs tools with the user's rights for any local process holding the token; the token is in a
  600 file, as in JetBrains. No change.
