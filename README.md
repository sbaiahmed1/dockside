<div align="center">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/night.webp">
  <img width="100%" src=".github/assets/day.webp" alt="Dockside">
</picture>

  <p><strong>Run your React Native or Expo app beside your code.</strong><br>
  Use the iOS Simulator or Android emulator in WebStorm, IntelliJ IDEA or VS Code on macOS.</p>

  <p>
    <a href="https://plugins.jetbrains.com/plugin/36860-dockside"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/jetbrains-night.svg"><img src=".github/assets/jetbrains.svg" alt="Install for JetBrains" width="141"></picture></a>
    <a href="https://marketplace.visualstudio.com/items?itemName=sbaiahmed1.dockside-rn"><img src=".github/assets/vscode.svg" alt="Install for VS Code" width="136"></a>
  </p>
</div>

<picture>
  <source media="(max-width: 600px)" srcset=".github/assets/inspect-mobile.svg">
  <img width="100%" src=".github/assets/inspect-example.svg" alt="An illustration of selecting Cape Bon in the app, opening its JSX and changing the font size from 22 to 30.">
</picture>

<p align="center">Select a title to open its JSX. Edit the font size and save it to your code.</p>

<details align="center"><summary><strong>Watch the edit in WebStorm</strong></summary>
<picture>
<source media="(prefers-reduced-motion: reduce)" srcset=".github/assets/inspect.png">
<img src=".github/assets/inspect.webp" width="100%" alt="Selecting a product title in the simulator opens its JSX in WebStorm. Write to Code saves a new font size for the title.">
</picture>
</details>

## Quick start

1. Open your React Native or Expo project.
2. In Dockside, choose a simulator or emulator and select **Run App**.
3. Turn on **Inspect Element** and select a title in the app. The editor opens its JSX.

<details><summary>Requirements</summary>
<ul>
<li>WebStorm or IntelliJ IDEA 2026.3+ on macOS, or VS Code 1.106+ on a Mac with Apple silicon</li>
<li>React Native 0.76+ or Expo SDK 52+</li>
<li>Xcode with a simulator for iOS</li>
<li>Android SDK with a virtual device for Android</li>
</ul>
</details>

## Features

<table>
<tr>
<td width="50%"><img src="website/img/1-timeline.jpg" alt="The timeline under a replay of the screen"><br>Replay the last 30 seconds of taps, requests and errors</td>
<td width="50%"><img src="website/img/3-network.jpg" alt="The network inspector"><br>Mock a response or resend an edited request</td>
</tr>
<tr>
<td width="50%"><img src="website/img/2-accessibility.jpg" alt="The accessibility audit"><br>Find missing accessibility labels and low contrast</td>
<td width="50%"><img src="website/img/4-app-commands.jpg" alt="Commands and panels registered by the app"><br>Add your app's own commands and panels</td>
</tr>
</table>

- Edit styles on the device and save the changes to your code
- Check app icons and permissions before a release

[Screenshot tour](https://sbaiahmed1.github.io/dockside/#tour)

<details open><summary>Connect an agent</summary>
<p>An agent can use <a href="packages/mcp">dockside-mcp</a> to inspect a failed request and retry checkout after a fix.</p>

```sh
claude mcp add --scope user dockside -- npx -y dockside-mcp
```
</details>

<details><summary>Preview a component</summary>
<p>Use <a href="packages/preview">dockside-preview</a> to show one component on the device and edit its props.</p>
</details>

---

<p align="center">
<a href="https://open-vsx.org/extension/sbaiahmed1/dockside-rn">Open VSX</a> &middot;
<a href="PRIVACY.md">Privacy</a> &middot;
<a href="CONTRIBUTING.md">Development</a> &middot;
<a href="LICENSE">MIT license</a>
</p>
