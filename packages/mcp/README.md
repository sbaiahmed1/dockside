# dockside-mcp

Connects Claude and other AI agents to Dockside, the React Native and Expo plugin for WebStorm and extension for
VS Code. The agent can see and drive the iOS simulator or Android emulator, run the app, read its logs and
network traffic, inspect components, and audit accessibility.

## Setup

WebStorm or VS Code must be open with your project and Dockside installed. The easiest way is
**Tools | Connect an AI Agent to Dockside…** in WebStorm, or **Dockside: Connect an AI Agent to Dockside…** in VS Code's
Command Palette. It adds Dockside to Claude Code, Claude Desktop, and to Cursor, Codex and GitHub Copilot (its CLI and its
JetBrains plugin) when this Mac has them. Only how Dockside is started changes: other
servers and what you set for Dockside stay, and a copy of the old file is kept beside it as `.bak`. For Claude Code its own
`claude mcp` command does this: it replaces Dockside's entry, without a copy.

For Claude Code, and for Cursor, Codex and GitHub Copilot CLI, it also puts one short skill in `~/.claude/skills/dockside`
(under `CLAUDE_CONFIG_DIR` when you set it) or `~/.agents/skills/dockside`: how to combine the tools to check a change, find a bug or prepare a release. Adding Dockside
again replaces it with the current version. It is in this package's `skills` folder too, to copy by hand.

Or by hand:

**Claude Code**

```sh
claude mcp add --scope user dockside -- npx -y dockside-mcp
```

**Claude Desktop** (`~/Library/Application Support/Claude/claude_desktop_config.json`)

```json
{
  "mcpServers": {
    "dockside": { "command": "npx", "args": ["-y", "dockside-mcp"] }
  }
}
```

**Cursor** (`~/.cursor/mcp.json`): the same as Claude Desktop, with `"type": "stdio"` in the entry.

**Codex** (`~/.codex/config.toml`, shared by the command, the editor extension and the ChatGPT app)

```toml
[mcp_servers.dockside]
command = "npx"
args = ["-y", "dockside-mcp"]
startup_timeout_sec = 60
tool_timeout_sec = 1200   # Codex stops a tool after 60 s, and a native build takes longer
```

**GitHub Copilot CLI**

```sh
copilot mcp add dockside -- npx -y dockside-mcp
```

Any other MCP client: start `npx -y dockside-mcp`; it speaks MCP over stdio.

## How it finds Dockside

Each WebStorm running Dockside, and each VS Code window's Dockside, writes `~/.dockside/instances/<pid>.json`
(readable only by you): a local port, a key, and the open projects. This package reads those files on every
call, so it keeps working when the editor restarts, and it picks the project from the folder the agent works in.
Set `DOCKSIDE_PROJECT` to choose another.

While the editor is closed the tools are still listed, and calling one says to open the project. The
`dockside_status` tool shows what it is connected to, and whether the rest is in place: the app, the selected device,
the running app, Xcode and the Android SDK, each with what to do when it is missing. In a terminal:
`npx -y dockside-mcp call dockside_status`.

## Tools that are not listed, and scripts

Every tool in an agent's list takes up some of its context, so the ones seldom needed are left out: `rn_translations`,
`rn_app_size`, `rn_release_checks`, `rn_memory`, `rn_send_push`, `rn_phone`, `rn_send_file`, `rn_fold`, `rn_state_jump`,
`rn_app_files`, `rn_inspect_mode` and `rn_status` (part of `dockside_status`). An agent reads about them with `rn_more_tools` and
runs them as a step of `rn_sequence`. The IDE's own MCP server still lists them all.

A script can run any tool, while the editor is open with the project:

```sh
npx -y dockside-mcp tools                 # all of them
npx -y dockside-mcp tools rn_app_size     # one, with its arguments
npx -y dockside-mcp call rn_release_checks '{"kind":"security"}'
```

The answer goes to stdout. When the tool fails, its message goes to stderr and the exit code is 1; it is 2 when the command
itself is wrong. Scripts share one name when they drive a device (see [Several agents](#several-agents)), so one script can
make several calls in a row.

## UI tests

An agent records a test with `rn_flow_record`: it plays Maestro steps on the device and keeps those that pass, then saves them
as a [Maestro](https://maestro.dev) flow in the app's `.maestro` folder. `rn_flow_run` plays one, and so do **Run Test** in the
editor and `maestro test .maestro/<name>.yaml` in CI. Dockside plays the common commands. A flow with another one is not
played at all, and the answer names the line.

A flow can also check what the app sent since its last tap, swipe or other step that does something:

```yaml
- tapOn: "Send"
# dockside: - assertRequest: {"url": "/orders", "method": "POST", "status": "201"}
# dockside: - assertNoRequest: {"url": "analytics"}
```

`url` is part of the URL or of a GraphQL operation's name, `body` a text in the request or, for `assertRequest`, also in the response, `status` a code or
`4xx`, `timeout` in milliseconds. These lines are comments, so Maestro skips them: they are checked in Dockside only.
What the app sends while it starts is not seen.

A secret stands in a flow by its name, `${APP_PASSWORD}`. Dockside looks it up as below; give it to Maestro with
`maestro test -e APP_PASSWORD=… <file>`.

## Passwords and other secrets

An agent types a secret by its name: `rn_type_text` with `{{secret:APP_PASSWORD}}` (also the clipboard setting of
`rn_device_settings`). Dockside puts the value in on your Mac, and writes the name in its place wherever the value shows
in what the agent reads: requests, logs, storage, evaluated JavaScript, the text on the screen, bug reports.

Define the value in one of these; the first that has the name wins:

1. `DOCKSIDE_SECRET_APP_PASSWORD` in your shell's environment
2. `DOCKSIDE_SECRET_APP_PASSWORD=…` in the app's `.env.local`, then in its `.env`
3. `APP_PASSWORD=…` in `~/.dockside/secrets.env`, for every project

Put quotes around a value with spaces or a `#`. Keep the file you choose out of git: Expo's template ignores `.env.local`,
but not `.env`, which many projects commit.

What this does not cover:

- **Pictures.** `rn_screenshot` and recordings show what the screen shows. Use a secure text field for passwords.
- **Short values.** Fewer than four characters are not hidden, and fewer than six only where they stand alone, as in `"pin":"4711"`.
- **An agent that wants the value.** Code it runs in the app can read it and write it in another form.

## Several agents

One agent at a time drives a device. It has the device from its first tap, launch or other change until a minute after
its last one, also across editors: WebStorm and VS Code share `~/.dockside/leases`. While that folder cannot be
written, each editor only knows of its own agents. Another agent's tool that would change something on the device
fails, and says who has it and for how long. Tools that only read, such as `rn_screen` and `rn_logs`, always work, as
do a sequence of only such tools and `rn_translations`, which edits files. You are never held back in the editor.
Subagents that share one connection count as one agent.

## What an agent called

Dockside writes every tool call that reaches it to `dockside-mcp-calls.log`: the time, the project, the tool, how
long it took, whether it worked and its arguments. `dockside_status` is there as the `rn_status` it asks for. Calls made while the editor is closed
never reach Dockside and are not in the log. Neither are calls refused before a tool is found: an
unknown tool, or no single open project to run it in.

Only the arguments named `text` and `value` (typed text, stored values) are hidden: the log gives their length, and
leaves out the error message of a call that carried one. Every other argument is written, up to 200 characters,
including the headers and bodies of `rn_network_mocks`. Read the file before you share it. In WebStorm the
file is in the IDE's log folder (**Help › Show Log in Finder**). In VS Code it is in the extension's log folder
(**Developer: Open Extension Logs Folder**, then `sbaiahmed1.dockside-rn`). Past 1 MiB, the older lines move to
`dockside-mcp-calls.log.1`.

## Requirements

Node.js 18.17 or later. Dockside and this package check each other's version and say which one to update when
they don't match.

VS Code's own chat (agent mode) does not need this package: the Dockside extension offers its tools there
directly.
