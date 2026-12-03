# @dockside/mcp

Connects Claude and other AI agents to Dockside, the React Native and Expo
plugin for WebStorm. The agent can see and drive the iOS simulator or Android emulator, run the app, read its
logs and network traffic, inspect components, and audit accessibility.

## Setup

WebStorm must be open with your project and the Dockside plugin installed. The easiest way is
**Tools | Connect Claude to Dockside…** in WebStorm, which adds it for you. Or by hand:

**Claude Code**

```sh
claude mcp add --scope user dockside -- npx -y @dockside/mcp
```

**Claude Desktop** (`~/Library/Application Support/Claude/claude_desktop_config.json`)

```json
{
  "mcpServers": {
    "dockside": { "command": "npx", "args": ["-y", "@dockside/mcp"] }
  }
}
```

Any other MCP client: start `npx -y @dockside/mcp`; it speaks MCP over stdio.

## How it finds Dockside

Each WebStorm running Dockside writes `~/.dockside/instances/<pid>.json` (readable only by you): a local port,
a key, and the open projects. This package reads those files on every call, so it keeps working when WebStorm
restarts, and it picks the project from the folder the agent works in. Set `DOCKSIDE_PROJECT` to choose another.

While WebStorm is closed the tools are still listed, and calling one says to open the project. The
`dockside_status` tool shows what it is connected to.

## Requirements

Node.js 18.17 or later. The Dockside plugin and this package check each other's version and say which one to
update when they don't match.
