# Dockside for VS Code

Run your React Native or Expo app beside your code. Dockside puts the iOS Simulator or the Android emulator in
VS Code's side bar, so you can tap, inspect and debug the app without leaving the editor.

## Quick start

1. Open your React Native or Expo project.
2. Open **Dockside** in the secondary side bar, choose a simulator or emulator and select **Run App**.
3. Turn on **Inspect Element** (<kbd>Cmd</kbd>+<kbd>Alt</kbd>+<kbd>I</kbd>) and select a title in the app. The
   editor opens its JSX.

### Requirements

- VS Code 1.106 or later on a Mac with Apple silicon
- React Native 0.76+ or Expo SDK 52+
- Xcode with a simulator for iOS
- Android SDK with a virtual device for Android

## Features

### Run and debug

- Run, rebuild and reload the app, with Expo, the React Native CLI or your own build commands
- Switch between build flavours (`APP_ENV` values, `eas.json` profiles)
- Attach VS Code's debugger to Hermes and stop at breakpoints
- Read JavaScript and native logs, and open a log line in the editor
- Inspect network requests, mock a response or resend an edited request, and slow the network down
- See crashes with their stack
- Open a route or a deep link, and go back in the app
- Change the device's appearance, text size, language, location and permissions, or send a push notification

### Inspect

- Select an element on the device to open its JSX, or put the cursor in a JSX tag to outline it on the device
- Browse the component tree, and edit styles on the device and save them to your code
- Preview one component on the device and edit its props
- Audit accessibility: missing labels and roles, low contrast, text that ignores the text size, with quick
  fixes in the editor
- Lay a Figma frame or an image over the screen, and slow down or step through animations

### Understand

- Replay the last 30 seconds of taps, requests, logs and errors, and export them as a bug report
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

Agents get the same tools: they can take screenshots, tap, read logs and requests, and inspect components.

- VS Code's chat in agent mode gets them as an MCP server. Turn this off with `dockside.mcp.provideToVsCodeChat`.
- For Claude Code or Claude Desktop, run **Dockside: Connect Claude to Dockside…**, or:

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

## Links

- [Dockside for WebStorm and IntelliJ IDEA](https://plugins.jetbrains.com/plugin/36860-dockside)
- [Issues](https://github.com/sbaiahmed1/dockside/issues)
- [Source and development](https://github.com/sbaiahmed1/dockside/blob/main/CONTRIBUTING.md)
- [MIT license](https://github.com/sbaiahmed1/dockside/blob/main/LICENSE)
