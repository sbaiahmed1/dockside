<p align="center">
  <img width="100%" src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/banner.jpg" alt="Dockside">
</p>

<h3 align="center">Run your React Native or Expo app beside your code.</h3>

<p align="center">
  The iOS Simulator or the Android emulator, in VS Code's side bar.<br>
  Tap the app, select an element and land on its JSX.
</p>

<p align="center">
  <a href="#quick-start"><b>Quick start</b></a> ·
  <a href="#features"><b>Features</b></a> ·
  <a href="#agents"><b>Agents</b></a> ·
  <a href="#settings"><b>Settings</b></a> ·
  <a href="https://github.com/sbaiahmed1/dockside"><b>GitHub</b></a>
</p>

<p align="center">
  <img width="100%" src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/inspect.jpg" alt="VS Code with a product list on the iPhone simulator in the side bar. Selecting a product title opened its Text tag in the editor and shows its box model and styles.">
</p>

<p align="center"><sub>Select a title on the device: the editor opens its <code>&lt;Text&gt;</code>, and Dockside shows its box model and styles.</sub></p>

## Quick start

1. Open your React Native or Expo project.
2. Open **Dockside** in the secondary side bar, choose a simulator or emulator and select **Run App**.
3. Turn on **Inspect Element** (<kbd>Cmd</kbd>+<kbd>Alt</kbd>+<kbd>I</kbd>) and select a title in the app. The
   editor opens its JSX.

> **Requirements:** VS Code 1.106+ on a Mac with Apple silicon · React Native 0.76+ or Expo SDK 52+ · Xcode with
> a simulator for iOS · Android SDK with a virtual device for Android

## Features

<table>
<tr>
<td width="50%" valign="top">
<img src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/panel-inspect.jpg" alt="The component tree, box model and styles of a selected title">
<p><b>Inspect</b><br>Browse the component tree, edit styles on the device and save them to your code.</p>
</td>
<td width="50%" valign="top">
<img src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/panel-a11y.jpg" alt="The accessibility audit listing errors and warnings with their EN 301 549 clauses">
<p><b>Audit accessibility</b><br>Missing labels, small targets and low contrast, with the issues in the editor and quick fixes.</p>
</td>
</tr>
<tr>
<td width="50%" valign="top">
<img src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/panel-timeline.jpg" alt="The timeline of taps, routes, logs, requests and state changes beside a replay of the screen">
<p><b>Replay the last 30 seconds</b><br>Taps, routes, requests, logs and state changes on one timeline. Export it as a bug report.</p>
</td>
<td width="50%" valign="top">
<img src="https://raw.githubusercontent.com/sbaiahmed1/dockside/main/.github/assets/vscode/panel-network.jpg" alt="The network inspector showing the headers of a request">
<p><b>Inspect the network</b><br>Read requests and responses, mock a response, resend an edited request or slow the network down.</p>
</td>
</tr>
</table>

### Run and debug

- Run, rebuild and reload the app, with Expo, the React Native CLI or your own build commands
- Switch between build flavours (`APP_ENV` values, `eas.json` profiles)
- Attach VS Code's debugger to Hermes and stop at breakpoints
- Read JavaScript and native logs, open a log line in the editor, and prepare a request in the chat to fix an error
- See crashes with their stack
- Open a route or a deep link, and go back in the app
- Change the device's appearance, text size, language, location and permissions, or send a push notification

### Inspect

- Select an element on the device to open its JSX, or put the cursor in a JSX tag to outline it on the device
- Preview one component on the device and edit its props
- Lay a Figma frame or an image over the screen, and slow down or step through animations

### Understand

- Profile the CPU and React renders, and compare heap snapshots
- Read the app's Redux, Zustand, Jotai and React Query state, jump back to an earlier state, and edit its storage
- Add your app's own commands and panels
- Record the screen, or record a test and run it on another device

### Ship

- Check app icons, permissions and store requirements before a release
- Find security problems, and see the app's size and what its bundle is made of
- Find untranslated text and check layouts in other languages
- Start EAS builds and updates
- Run Expo Doctor, and upgrade Expo or React Native with a diff of the changes
- Check readiness for the New Architecture

## Agents

Agents get the same tools: they can see what is on the screen, tap, type, read logs and requests, and inspect components.
After each action on the device they are told what is on the screen now, or only what changed. They can wait for an element, a still screen or a network request instead of looking again.

- VS Code's chat in agent mode gets them as an MCP server. Turn this off with `dockside.mcp.provideToVsCodeChat`.
- For Claude Code, Claude Desktop, Cursor, Codex or GitHub Copilot CLI, run **Dockside: Connect an AI Agent to Dockside…**.
  For Claude Code you can also run:

  ```sh
  claude mcp add --scope user dockside -- npx -y dockside-mcp
  ```

## Settings

Search for **Dockside** in the settings. The most used:

| Setting | What it does |
|---|---|
| `dockside.build.mode` | How the app is built: detected, Expo, React Native CLI or your own commands |
| `dockside.metro.port` | The bundler's port: `0` reuses the project's bundler, or picks a free port |
| `dockside.debugger.autoAttach` | Attach the debugger when the app connects |
| `dockside.inspector.followEditorCursor` | Outline on the device the element the cursor is in |
| `dockside.accessibility.checkWhileTyping` | Check accessibility as you type |

## Privacy

Dockside has no telemetry. Everything stays on your machine, apart from public package information for upgrades
and the Figma frames you load. See [Privacy](https://github.com/sbaiahmed1/dockside/blob/main/PRIVACY.md).

---

<p align="center">
  <a href="https://plugins.jetbrains.com/plugin/36860-dockside">Dockside for WebStorm and IntelliJ IDEA</a> ·
  <a href="https://github.com/sbaiahmed1/dockside/issues">Issues</a> ·
  <a href="https://github.com/sbaiahmed1/dockside/blob/main/CONTRIBUTING.md">Contributing</a> ·
  <a href="https://github.com/sbaiahmed1/dockside/blob/main/LICENSE">MIT license</a>
</p>
