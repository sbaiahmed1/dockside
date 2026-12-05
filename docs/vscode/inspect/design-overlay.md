# Design overlay

**Phase:** P3 · **Status:** not started

## Goal

A Design view lays a design over the device screen: an image file, a picture pasted from the clipboard (Figma's
"Copy as PNG"), or a Figma frame rendered from its link with a personal access token. The design is drawn
semi-transparent (Overlay, with an opacity slider) or as a Difference picture (black where device and design
match). Each design belongs to one screen (the current route, or the open preview) or to every screen, and is
kept in `.dockside/design/` so it is there next time and can be committed. Same as the JetBrains Design tab; the
token moves from the IDE password safe to VS Code `SecretStorage`.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/overlay/DesignOverlayService.kt` (`Mode` OVERLAY / DIFFERENCE,
  `Settings` (designs: screen key → file, opacity 0.05–1, mode, visible) saved as `.dockside/design/designs.json`,
  `screenKey` = `preview:<title>` or the route's display, `EVERY_SCREEN = "*"`, `setDesign`, `remove`,
  `setOpacity`, `setMode`, `setVisible`, `dropCache`; Figma: `figmaToken` in `PasswordSafe`, `renderFigma`
  (`/v1/images/<file>?ids=<node>&format=png&scale=2`, `X-Figma-Token`, 403 / 404 messages, `dockside.figmaApi`
  system property), `parseFigmaLink` (`file`/`design`/`proto` paths, branches, `node-id` `12-34` → `12:34`),
  `difference(device, design)`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DesignPanel.kt` (This screen / Every screen, Choose Image… (png,
  jpg, jpeg, webp, gif, bmp), Paste Image, Figma Frame… (link prompt, then password prompt for the token),
  opacity slider, Overlay / Difference, Show the design, Remove; status texts "Run the app to choose its
  screen.", "No design yet.", "Showing the design for every screen.", "Asking Figma for the frame…")
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DeviceScreen.kt`, `plugin/src/main/kotlin/dev/dockside/ui/OverlayPainters.kt`
  (drawing over the frame)
- Tests: `plugin/src/test/kotlin/dev/dockside/overlay/OverlaysTest.kt`

## Core work

`DesignOverlayService` moves to `core` with two replacements: `PasswordSafe` → a `SecretStore` interface in
`core` (JetBrains: `PasswordSafe`; daemon: the token is passed in by the extension per call, never stored by the
daemon), and `project.basePath` → `DocksideContext.projectRoot`. The image is not sent over JSON-RPC: the daemon
serves the design file to the webview through the frame/asset WebSocket or the webview reads it from
`.dockside/design/` directly (`localResourceRoots`). Drawing happens in the webview: Overlay is CSS opacity;
Difference is a canvas `globalCompositeOperation = "difference"` over the device frame, which matches
`difference()` (absolute per-channel difference, design scaled to the frame's width, drawn from the top, white
fill below).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `design.state` | request | `{}` → `{ settings: { designs: Record<string, string>, opacity, mode: "OVERLAY"\|"DIFFERENCE", visible }, screenKey: string \| null, shown?: { key, file } }` |
| `design.setImage` | request | `{ everyScreen: boolean, path?: string, pngBase64?: string }` → `{ key, file }` (path: a chosen file, copied into `.dockside/design/`; base64: a pasted picture) |
| `design.importFigma` | request | `{ everyScreen: boolean, link: string, token: string }` → `{ key, file }`; errors carry the Figma message |
| `design.remove` | request | `{ key: string }` → `{}` |
| `design.setOpacity` | request | `{ opacity: number }` → `{}` |
| `design.setMode` | request | `{ mode: "OVERLAY" \| "DIFFERENCE" }` → `{}` |
| `design.setVisible` | request | `{ visible: boolean }` → `{}` |
| `design/shown` | event | `{ key, file, opacity, mode } \| null` (changes with the route, the open preview and the settings) |

## VS Code surface

- Webview view `dockside.design`: This screen / Every screen radio, Choose Image…, Paste Image, Figma Frame…,
  opacity slider, Overlay / Difference, Show the design, Remove, status line.
- Commands: `dockside.design.chooseImage` (`window.showOpenDialog` with filters png, jpg, jpeg, webp, gif, bmp),
  `dockside.design.pasteImage`, `dockside.design.figmaFrame` (`showInputBox` for the link, then the token from
  `ExtensionContext.secrets` or a `showInputBox({ password: true })` prompt stored with `secrets.store`),
  `dockside.design.forgetFigmaToken`, `dockside.design.toggle`.
- Device view: an overlay layer under the inspector and accessibility layers.

## Sub-features

- [ ] **Design per screen or for every screen**: the shown design follows the route or the open preview.
  - core: `screenKey`, `update` on route / preview / settings changes.
  - protocol: `design.state`, `design/shown`.
  - extension: radio buttons; status texts identical to `DesignPanel`.
  - test: Kotlin unit test of the key choice (screen first, then `*`); e2e: set a design on Home, navigate to
    Explore, it disappears; set one for every screen, it shows everywhere.
- [ ] **Choose an image file**.
  - core: `setDesign` (copy as `<key>-<millis>.png`, old file deleted, `visible = true`).
  - protocol: `design.setImage { path }`.
  - extension: open dialog.
  - test: contract test that `designs.json` and the file are written under `.dockside/design/`.
- [ ] **Paste an image**: Figma "Copy as PNG".
  - core: `setDesign` from decoded PNG bytes.
  - protocol: `design.setImage { pngBase64 }`.
  - extension: the webview handles the `paste` event (`ClipboardEvent.clipboardData.items` of type `image/*`)
    and sends the bytes; the command focuses the view and asks the user to press the paste shortcut.
  - test: webview unit test with a synthetic paste event; manual check with a Figma copy.
- [ ] **Figma frame**: render a frame from its link.
  - core: `parseFigmaLink`, `renderFigma` (honours `dockside.figmaApi` for tests).
  - protocol: `design.importFigma`.
  - extension: link prompt, token from `SecretStorage`; "Asking Figma for the frame…"; 403 / 404 messages shown
    as they are; on 403 offer to forget the token.
  - test: Kotlin tests of `parseFigmaLink` stay; contract test against a local fake Figma API.
- [ ] **Overlay and opacity**.
  - core: `setOpacity` (clamped 0.05–1), `setMode`.
  - protocol: `design.setOpacity`, `design.setMode`, `design/shown`.
  - extension: CSS opacity on an `<img>` scaled to the frame's width, aligned to the top.
  - test: webview snapshot test.
- [ ] **Difference mode**.
  - core: `difference()` kept for tests and for non-webview uses.
  - protocol: `design.setMode`.
  - extension: canvas compositing with `difference` over each new frame (only while the view is visible).
  - test: webview test comparing the canvas output with `difference()` on the `OverlaysTest` images.
- [ ] **Show / hide and remove**.
  - core: `setVisible`, `remove`.
  - protocol: `design.setVisible`, `design.remove`.
  - extension: checkbox and button.
  - test: contract test that `remove` deletes the file.
- [ ] **Memory**: drop cached images when memory is low.
  - core: `dropCache` called by the daemon's memory watcher.
  - protocol: none.
  - extension: none.
  - test: Kotlin unit test.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`overlay/DesignOverlayService.kt`, `SecretStore`)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md)
- [foundations/webview-ui.md](../foundations/webview-ui.md) (image assets, canvas layers)
- [run-debug/device.md](../run-debug/device.md), [run-debug/router.md](../run-debug/router.md)
- [component-previews.md](component-previews.md) (preview screen keys)

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. With the app on Home, Choose Image… with a screenshot of Home: it is drawn over the device at 50 % opacity.
2. Switch to Difference: matching areas are black.
3. Navigate to Explore: no design. Add one for Every screen: it shows on every route.
4. Paste a PNG copied from Figma (or any image editor): it becomes the design of the current screen.
5. Figma Frame… with a link and a token: the frame appears; the token is not asked again in the next session.
6. Reload VS Code: the designs are still there (`.dockside/design/designs.json`).

## Gaps, risks, open questions

- Clipboard images: VS Code's `env.clipboard` reads text only, so pasting relies on the webview's DOM paste
  event; whether it receives image data on every platform (macOS, Windows, Linux) is to verify.
- Difference in the webview uses displayed (possibly downscaled) frames; the JetBrains version uses full frames.
  Acceptable for a visual aid.
- The Figma token is per machine in `SecretStorage`; JetBrains kept it in the IDE's password safe. No migration.
