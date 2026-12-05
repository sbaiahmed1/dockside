# MCP for agents

**Phase:** P4 · **Status:** not started

## Goal

Agents outside the editor (Claude Code, Claude Desktop, any MCP client) use Dockside's tools while the project
is open in VS Code exactly as they do with WebStorm: `dockside-mcp` (`packages/mcp`) finds the running Dockside
through `~/.dockside/instances/<pid>.json` and calls its loopback MCP endpoint, with no change to the package's
protocol. The daemon hosts that endpoint and writes the instance file with `ide: "vscode"`. A **Connect Claude to
Dockside** command adds `dockside-mcp` to Claude Code or Claude Desktop, as the JetBrains settings page does.
In addition, VS Code's own chat (agent mode) gets the same tools through an MCP server definition provider
pointing at the daemon's endpoint, which replaces the JetBrains `mcpServer.mcpToolset` integration.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/mcp/DocksideMcpServer.kt` (`McpEndpoint`: Streamable HTTP answered
  with plain JSON, no sessions; `POST` only (405 with `Allow: POST`); `Origin` must be loopback (403); `Authorization:
  Bearer <token>` (401); methods `initialize` (versions `2024-11-05`, `2025-03-26`, `2025-06-18`; capability
  `tools`; `serverInfo` `dockside`), `ping`, `tools/list`, `tools/call` (project from `X-Dockside-Project`, the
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

## Core work

`McpEndpoint`, `McpHttp`, `DocksideTools`, `DebugTools` and `ClaudeSetup` move to `core`. Changes:

- `Project` in tools and `chooseProject` → `DocksideContext`; the daemon has one context per workspace folder
  that is a React Native project, so `projects()` lists those.
- `DocksideMcpServer` becomes two pieces: an `McpHost` in `core` (token, HTTP server, instance file writer with
  `ide` and version injected) used by the JetBrains plugin (`ide` = `ApplicationInfo.fullApplicationName`, as
  today) and by the daemon (`ide` = `"vscode"`, `version` = the extension and daemon version). The daemon
  starts it at launch and deletes the file on exit (shutdown hook kept for crashes; `dockside-mcp` also skips
  files of dead pids).
- `ClaudeSetup`: `EnvironmentUtil` → core shell environment reader; `CapturingProcessHandler` +
  `GeneralCommandLine` → core process runner; `RnProjectDetector`/`NodeCommands` are core after extraction.
- `DocksideMcpToolset` stays JetBrains-only (no VS Code counterpart needed).
- Tools with UI side effects raise daemon events the extension follows: `rn_select_device` → `device/selected`
  (the extension reveals the device view), `rn_inspect_mode` / `rn_inspect_at` → `inspector/mode`,
  `inspector/shown` ([element-inspector.md](../inspect/element-inspector.md)).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `mcp.info` | request | `{}` → `{ url: "http://127.0.0.1:<port>/mcp", token, protocol: 1, version, instanceFile }` |
| `mcp.launch` | request | `{}` → `{ command, args: string[], path, display }` (the `dockside-mcp` launch line) |
| `mcp.addToClaudeCode` | request | `{}` → `{ ok: boolean, message }` (message includes the manual command when `claude` is not found) |
| `mcp.addToClaudeDesktop` | request | `{}` → `{ ok: boolean, message }` |
| `workspace.setFolders` | request | `{ folders: [{ name, path }] }` → `{ projects: [{ name, path }] }` (rewrites the instance file; defined in [extension-shell.md](../foundations/extension-shell.md)) |
| `mcp/changed` | event | `{ url, token, version }` (endpoint restarted) |
| `mcp/toolCalled` | event | `{ tool, ok: boolean }` (status bar activity, optional) |

Instance file written by the daemon (unchanged schema, so `readInstances` accepts it):

```json
{ "pid": 12345, "port": 47822, "token": "…48 hex…", "protocol": 1, "version": "x.y.z", "ide": "vscode",
  "projects": [{ "name": "expo-app", "path": "/…/examples/expo-app" }] }
```

## VS Code surface

- Command `dockside.connectClaude` ("Connect Claude to Dockside…"): QuickPick with "Add to Claude Code", "Add to
  Claude Desktop", "Copy the Claude Code command"; result shown with `showInformationMessage` /
  `showErrorMessage`.
- MCP server definition provider: `contributes.mcpServerDefinitionProviders: [{ "id": "dockside.mcp", "label":
  "Dockside" }]` and `vscode.lm.registerMcpServerDefinitionProvider("dockside.mcp", provider)` at activation.
  `provideMcpServerDefinitions` returns one `new vscode.McpHttpServerDefinition("Dockside", Uri.parse(url),
  { Authorization: "Bearer " + token, "X-Dockside-Project": folderPath }, version)` once the daemon is up
  (empty list before); `onDidChangeMcpServerDefinitions` fires on `mcp/changed` and on workspace folder
  changes. `resolveMcpServerDefinition` waits for the daemon if it is starting.
- Setting: `dockside.mcp.provideToVsCodeChat` (boolean, default `true`) to turn the provider off.
- Status bar: none by default; the Dockside status item tooltip shows "Agents: N tool calls" when
  `mcp/toolCalled` is enabled.

## Sub-features

- [ ] **Endpoint in the daemon**: Streamable HTTP, plain JSON, token, loopback, Origin check.
  - core: `McpEndpoint`, `McpHttp` unchanged; `McpHost` starts them.
  - protocol: `mcp.info`, `mcp/changed`.
  - extension: none beyond reading `mcp.info`.
  - test: `McpEndpointTest` moved to `core`; a daemon contract test posts `initialize`, `tools/list`,
    `tools/call rn_list_devices` with and without the token (401) and with a web Origin (403).
- [ ] **Instance file with `ide: "vscode"`**.
  - core: `McpHost` writer (`writePrivately`: 700 folder, 600 file, atomic rename), rewritten on folder changes,
    deleted on exit.
  - protocol: `workspace.setFolders`.
  - extension: sends workspace folders at startup and on `workspace.onDidChangeWorkspaceFolders`.
  - test: core unit test of the JSON and permissions; `packages/mcp/test/bridge.test.ts` gets a case reading a
    `vscode` instance; manual: kill the daemon with `kill -9`, `dockside_status` reports not running.
- [ ] **All 50 tools from VS Code**: same names, descriptions and schemas as `packages/mcp/tools.json`.
  - core: `DocksideTools.all` + `DebugTools.all` on `DocksideContext`.
  - protocol: tools run inside the daemon; UI-facing ones raise `device/selected`, `inspector/mode`,
    `inspector/shown`.
  - extension: reacts to those events (reveal device view, Inspect toggle).
  - test: `DocksideToolsTest` moved to `core`; a generated check that `tools/list` from the daemon equals
    `packages/mcp/tools.json` for protocol 1.
- [ ] **`dockside-mcp` unchanged**: finds the VS Code daemon and picks the project by folder.
  - core: none.
  - protocol: none (HTTP endpoint).
  - extension: none.
  - test: end-to-end: start VS Code with `examples/expo-app`, run `npx dockside-mcp` from that folder with an
    MCP inspector client, call `dockside_status` (says "Connected to vscode …") and `rn_screenshot`.
- [ ] **Wording that names WebStorm**: messages and docs say "WebStorm or VS Code".
  - core: tool descriptions that mention "the Dockside tool window" say "the Dockside view" neutrally.
  - protocol: none.
  - extension: none.
  - test: `packages/mcp` changes (`NOT_RUNNING` and the "Several projects are open in WebStorm" message in
    `packages/mcp/src/instances.ts`, the server instructions and update hints in `packages/mcp/src/bridge.ts`,
    `packages/mcp/README.md`) released as a `fix(mcp)` commit; `tools.json` regenerated if descriptions change
    (protocol stays 1).
- [ ] **Connect Claude to Dockside**: add to Claude Code and Claude Desktop.
  - core: `ClaudeSetup` (Node from the project, installed `dockside-mcp` or `npx -y dockside-mcp`, `claude`
    lookup, remove-then-add, Desktop config merge with `.bak`).
  - protocol: `mcp.launch`, `mcp.addToClaudeCode`, `mcp.addToClaudeDesktop`.
  - extension: `dockside.connectClaude` QuickPick; "Copy the Claude Code command" uses `env.clipboard.writeText`
    with `display()` of `claudeCodeCommand`.
  - test: `ClaudeSetupTest` moved to `core`; extension unit test of the QuickPick flow with a stubbed daemon.
- [ ] **VS Code chat (agent mode) gets the tools**: MCP server definition provider.
  - core: none (same endpoint).
  - protocol: `mcp.info`, `mcp/changed`.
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
2. Run **Connect Claude to Dockside… → Add to Claude Code**. In a terminal in `examples/expo-app`, start Claude
   Code and ask for a screenshot: `rn_screenshot` returns the device picture. `dockside_status` names vscode.
3. Ask Claude to tap a tab and read the logs: `rn_tap`, `rn_logs` work.
4. With WebStorm also open on another project, the agent in `examples/expo-app` still reaches VS Code (the
   daemon took another port).
5. In VS Code chat, agent mode lists the Dockside tools; "take a screenshot of the device" works.
6. Close VS Code: the instance file is gone; `dockside_status` says Dockside isn't running.

## Gaps, risks, open questions

- Verified with Context7 (VS Code API reference): `contributes.mcpServerDefinitionProviders`,
  `vscode.lm.registerMcpServerDefinitionProvider`, `McpServerDefinitionProvider` (`onDidChangeMcpServerDefinitions`,
  `provideMcpServerDefinitions`, `resolveMcpServerDefinition`), `McpHttpServerDefinition(label, uri, headers?,
  version?)` with headers sent only to the server's origin, and `McpStdioServerDefinition(label, command, args?,
  env?, version?)`. A changed `version` makes VS Code offer to refresh the tools. The minimum VS Code version that has them is not
  checked yet: set `engines.vscode` accordingly.
- Not verified: that VS Code's Streamable HTTP client accepts plain `application/json` replies without an
  `Mcp-Session-Id` and a 405 on `GET` (both allowed by the MCP spec); that it sends no `Origin` header (the
  endpoint would answer 403 to a non-loopback origin). If either fails, return a `McpStdioServerDefinition`
  running `dockside-mcp` instead (with `DOCKSIDE_PROJECT` set), or relax the checks for a VS Code-only token.
- VS Code forks (Cursor, Windsurf) may lack the provider API; they still get the tools through `dockside-mcp`.
- Claude Desktop's config path in `ClaudeSetup` is macOS only; VS Code users on Windows and Linux need
  `%APPDATA%\Claude\claude_desktop_config.json` and the Linux equivalent. To add in `core`, with tests.
- One daemon per VS Code window: several windows give several instance files; `choose` already picks by folder.
- The endpoint runs tools with the user's rights for any local process holding the token; the token is in a
  600 file, as in JetBrains. No change.
