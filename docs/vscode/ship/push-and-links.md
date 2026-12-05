# Push and links

**Phase:** P4 · **Status:** not started

## Goal

In VS Code, a Push & Links view composes and sends notifications (title, body, JSON data) and deep links to the
selected simulator or emulator, and keeps them as presets (to start with: a link to the app's scheme and an "Order
shipped" notification). On the iOS simulator the notification is a real APNs payload sent with `simctl push`; if
the app may not show notifications, the user is offered to allow them (the simulator restarts) and send again. On
the Android emulator, which cannot receive real pushes without Firebase, the notification is delivered inside the app
through expo-notifications so its received handlers run, or posted as a system notification without it. This is the
JetBrains Push & Links tab (`docs/plugin-roadmap.md` §7, "Push notifications and deep links").

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/settings/PushService.kt` (`@Service`; `Preset { name, kind
  ("push" \| "link"), title, body, data, url }` stored as JSON in `PropertiesComponent` under
  `dockside.push.presets`; `defaults()`; `scheme()` from `app.json` `expo.scheme`; `openLink(url)` through
  `DeviceSettingsService.openUrl`; `sendNotification(title, body, data)` → `Sent { ok, how, notAllowed }`: iOS
  APNs payload (`aps.alert`, `sound`, `body` = data, data keys at top level) via `xcrun simctl push`, "not
  authorized" → `notAllowed`; Android: runtime `localNotification`, else `adb shell cmd notification post`).
- Uses: `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`openUrl`, also for physical
  iPhones through devicectl; `setPermission(NOTIFICATIONS, GRANT)`),
  `plugin/src/main/kotlin/dev/dockside/device/DeviceManager.kt`, `plugin/src/main/kotlin/dev/dockside/util/Cli.kt`,
  the run state (`AppRunner` app id).
- runtime-js: `runtime-js/src/testing.ts` handler `localNotification` (expo-notifications).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/PushPanel.kt`: presets list (🔔 / 🔗 + name), form Kind (push /
  link), Name, Title, Body, Data (JSON), Link (placeholder `<scheme>://path`), buttons **Send**, **Save Preset**,
  **Delete Preset** (confirmation); the "Allow Notifications" dialog ("Allow and Send" / "Cancel"); status line
  "Sent: …" / "Not sent: …" / "Opened …".
- MCP: `rn_send_push` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Example: `examples/expo-app/app.json` (`scheme: "expoapp"`).

## Core work

- `PushService` moves to `core` on `DocksideContext`. Device, run state, runtime bridge and device settings come
  from the context; `Cli` is already in `util`.
- Presets: `PropertiesComponent` is per-project IDE storage. In VS Code the extension keeps them in
  `ExtensionContext.workspaceState` (same per-workspace scope); the daemon only provides the defaults. The MCP tool
  does not use presets, so the daemon need not store them.
- The "allow and send again" flow stays in the UI layer (it needs a confirmation), using the device-settings
  permission request.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `push.send` | request | `{ title, body, data: string }` → `{ ok, how, notAllowed }` |
| `push.openLink` | request | `{ url }` → `{}` (error with the reason, e.g. "Run the app first…" on a physical iPhone) |
| `push.defaults` | request | `{}` → `{ scheme?: string, presets: Preset[] }` |
| `deviceSettings.setPermission` | request | `{ permission: "notifications", action: "grant" }` → `{}` (defined in `run-debug/device-settings.md`) |

## VS Code surface

- A **Push & Links** webview view in the `dockside` container: presets list, form, Send / Save Preset / Delete
  Preset, status line.
- Commands: `dockside.sendPush` (sends the form, or with a preset name argument), `dockside.openDeepLink` (an input
  box prefilled with `<scheme>://`; usable from the Command Palette without the view).
- Confirmations: `window.showWarningMessage(message, { modal: true }, "Allow and Send")` for the not-allowed case;
  `showWarningMessage("Delete <name>?", { modal: true }, "Delete")` for presets.
- Presets persisted with `context.workspaceState.update("dockside.push.presets", presets)`.

## Sub-features

- [ ] **Send a notification on the iOS simulator** (APNs payload, `simctl push`).
  - core: `PushService.sendNotification`, iOS branch.
  - protocol: `push.send`.
  - extension: Send; status "Sent: APNs payload sent with simctl push".
  - test: core unit test of the payload JSON; by hand with NotifyLab.
- [ ] **Not allowed on the simulator** → allow and send again.
  - core: `notAllowed` from the "not authorized" error.
  - protocol: `push.send` then `deviceSettings.setPermission`, then `push.send`.
  - extension: modal confirmation; "Allowing notifications: the simulator restarts…".
  - test: by hand after denying notifications for the app.
- [ ] **Send on the Android emulator** through expo-notifications in the app, else a system notification.
  - core: Android branch (runtime `localNotification`, `adb shell cmd notification post`).
  - test: by hand with NotifyLab; contract test with a fake runtime answer.
- [ ] **Data as JSON**: must be an object ("The data is not a JSON object").
  - core: validation unchanged.
  - extension: JSON validity shown in the form before Send.
- [ ] **Open a deep link** (simulators, emulators, physical iPhones through the app).
  - core: `DeviceSettingsService.openUrl`.
  - protocol: `push.openLink`.
  - extension: Send with kind link; `dockside.openDeepLink`.
  - test: by hand, `expoapp://explore` opens the Explore tab.
- [ ] **Presets**: defaults from the app's scheme; save (replace by name), delete with confirmation; kept per
      workspace.
  - core: `push.defaults`.
  - extension: `workspaceState`.
  - test: extension unit test of save / replace / delete.
- [ ] **No app id**: "The app's id is not known: run it first"; no device: "No device selected".
  - core: unchanged messages.
- [ ] **MCP `rn_send_push`** through the same core call.

## Depends on

- [../run-debug/device.md](../run-debug/device.md) (selected device), [../run-debug/run.md](../run-debug/run.md)
  (app id), [../run-debug/device-settings.md](../run-debug/device-settings.md) (`openUrl`, permissions).
- [../foundations/core-extraction.md](../foundations/core-extraction.md),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md), [../foundations/testing.md](../foundations/testing.md).
- [../agents/mcp.md](../agents/mcp.md) for `rn_send_push`.

## Acceptance

On `examples/expo-app`, app run from VS Code:

1. iOS simulator: open Push & Links. The presets "Open the home screen" (`expoapp://`) and "Order shipped" are there.
   Open NotifyLab in the app; send a notification titled "Order shipped #42": the app reports it received.
2. Deny notifications for the app in the simulator, send again: the "Allow and Send" confirmation appears; accept:
   the simulator restarts, the app is launched again, and the notification arrives.
3. Kind link, `expoapp://explore`, Send: the Explore tab opens.
4. Save a preset, reload the VS Code window: the preset is still there. Delete it with confirmation.
5. Android emulator: steps 1 and 3; the status says it was delivered in the app through expo-notifications.

## Gaps, risks, open questions

- **Presets not shared between IDEs**: JetBrains keeps them in the IDE's workspace file, VS Code in
  `workspaceState`. Moving both to `.dockside/push-presets.json` would share them; decide whether that is wanted
  (it would also put them in the user's repository unless `.dockside` is ignored).
- **Restarting the simulator** to grant the notification permission affects the device view and Metro connection;
  the device and run documents must handle a device that goes away and comes back.
- **Physical Android phones** are not covered by the JetBrains feature beyond the `adb` system notification; same
  here.
