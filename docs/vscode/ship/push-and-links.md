# Push and links

**Phase:** P4 · **Status:** done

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

- `PushService` is in `core` on `DocksideContext` (`core/src/main/kotlin/dev/dockside/settings/PushService.kt`);
  its APNs payload is `PushService.iosPayload`.
- Presets: the core service keeps them in the context's key-value store. In the plugin that is the project's IDE
  storage; in the daemon it is the project's state file (`<globalStorage>/daemon/projects/<project>/state.json`), so
  VS Code reads and saves them through the daemon (see Settled).
- The "allow and send again" flow stays in the UI layer (it needs a confirmation), using the device-settings
  permission request.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `push.send` | request | `{ title, body, data: string }` → `{ ok, how, notAllowed }` |
| `push.openLink` | request | `{ url }` → `{}` (-32602 with the reason: no scheme, no device, "Run the app first…" on a physical iPhone) |
| `push.presets` | request | `{}` → `{ scheme?: string, presets: Preset[] }` (the saved ones, else the defaults) |
| `push.savePresets` | request | `{ presets: Preset[] }` → `{}` (-32602 for a blank name or a kind other than push or link) |
| `deviceSettings.setPermission` | request | `{ permission: "NOTIFICATIONS", action: "GRANT" }` → `{}` (defined in `run-debug/device-settings.md`) |

## VS Code surface

- A **Push & Links** tab under Ship in the Dockside webview: status line, presets list (bell or link icon), form
  (Kind, Name, Title, Body, Data (JSON) or Link), Send / Save Preset / Delete Preset. The data is checked as you type
  and Send is off while it is not a JSON object.
- Commands: `dockside.sendPush` ("Dockside: Send Push Notification": a preset by name argument, else a quick pick of
  the presets) and `dockside.openDeepLink` ("Dockside: Open Deep Link": an input box prefilled with `<scheme>://`, or
  a URL argument).
- Confirmations, from the extension (`PushControl`): `showWarningMessage(…, { modal: true }, "Allow and Send")` for
  the not-allowed case, `showWarningMessage("Delete <name>?", { modal: true }, "Delete")` for presets. The page asks
  through `view.pushSend` and `view.pushConfirmDelete`.
- Presets saved with `push.savePresets`.

## Sub-features

- [x] **Send a notification on the iOS simulator** (APNs payload, `simctl push`). (done: payload in `PushPayloadTest`)
  - core: `PushService.sendNotification`, iOS branch.
  - protocol: `push.send`.
  - extension: Send; status "Sent: APNs payload sent with simctl push".
  - test: core unit test of the payload JSON; by hand with NotifyLab.
- [x] **Not allowed on the simulator** → allow and send again. (done: by hand on the iPhone 17 simulator; the modal, the restart and the second send)
  - core: `notAllowed` from the "not authorized" error.
  - protocol: `push.send` then `deviceSettings.setPermission`, then `push.send`.
  - extension: modal confirmation; "Allowing notifications: the simulator restarts…".
  - test: by hand after denying notifications for the app.
- [x] **Send on the Android emulator** through expo-notifications in the app, else a system notification. (done: core unchanged; not run by hand in VS Code, see Acceptance results)
  - core: Android branch (runtime `localNotification`, `adb shell cmd notification post`).
  - test: by hand with NotifyLab; contract test with a fake runtime answer.
- [x] **Data as JSON**: must be an object ("The data is not a JSON object"). (done: checked in the form, `push.test.ts`)
  - core: validation unchanged.
  - extension: JSON validity shown in the form before Send.
- [x] **Open a deep link** (simulators, emulators, physical iPhones through the app). (done: the tab, and Open Deep Link from the Command Palette)
  - core: `DeviceSettingsService.openUrl`.
  - protocol: `push.openLink`.
  - extension: Send with kind link; `dockside.openDeepLink`.
  - test: by hand, `expoapp://explore` opens the Explore tab.
- [x] **Presets**: defaults from the app's scheme; save (replace by name), delete with confirmation; kept per
      workspace. (done: kept by the daemon per project; `push.test.ts`, the daemon test and the integration check)
  - core: `PushService.presets()` / `savePresets`, in the daemon's project state file.
  - protocol: `push.presets`, `push.savePresets`.
  - test: extension unit test of save / replace / delete.
- [x] **No app id**: "The app's id is not known: run it first"; no device: "No device selected". (done: the core messages, shown as "Not sent: …")
  - core: unchanged messages.
- [x] **MCP `rn_send_push`** through the same core call. (done: it already calls `PushService.sendNotification`; exposed in VS Code with [../agents/mcp.md](../agents/mcp.md))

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

## Settled during the work

- **Presets are kept by the daemon**, through core `PushService` and the project's key-value store
  (`<globalStorage>/daemon/projects/<key>/state.json`), not in `workspaceState`. This reuses the core defaults and
  their order, and the presets survive a window reload. The methods are `push.presets` (scheme and presets) and
  `push.savePresets` (the whole list); there is no `push.defaults`.
- **A blank name or an unknown kind is refused** by `push.savePresets` (invalid params), and `push.openLink` refuses
  a URL without a scheme: "Type a URL with its scheme, such as expoapp://explore."
- **Modals live in the extension** (`PushControl`): the page asks through the `view.pushSend` and
  `view.pushConfirmDelete` local requests, so "Allow and Send" and "Delete" are VS Code modals, as in the rest of
  the extension.
- **Cancel on "Allow and Send" keeps the honest status** from core: the push was delivered to the app if it is
  open, but iOS does not show it.
- **The APNs payload was extracted** to `PushService.iosPayload` so it can be unit tested; the JetBrains plugin
  sends the same bytes.
- **`dockside.sendPush`** takes a preset name, else shows a quick pick of the presets; **`dockside.openDeepLink`**
  takes a URL, else an input box prefilled with `<scheme>://`.
- **The plugin's `PushPanel` and `rn_send_push` are unchanged.**

## Acceptance results

Run on 2026-12-10 in VS Code 1.149.1 with the extension under development, `examples/expo-app`, iPhone 17
simulator (iOS 27.2):

1. Passed. The tab listed "Open the home screen" and "Order shipped". With NotifyLab open, "Order shipped" from
   "Dockside: Send Push Notification" made the app show "Received: Order shipped #42".
2. Passed. Notifications were not allowed for the app, so the "Allow and Send" modal appeared. Cancel kept the
   status "Sent: delivered to the app if it is open, but iOS does not show it…". Accepting restarted the
   simulator, launched the app again and sent: "Sent: APNs payload sent with simctl push". A second send went
   straight through.
3. Passed. "Dockside: Open Deep Link", prefilled with `expoapp://`, completed with `explore`: the Explore tab opened
   and the status read "Opened expoapp://explore".
4. Passed. "Hand test" was saved, was still in the quick pick after "Developer: Reload Window", and was deleted from
   the tab after the "Delete Hand test?" modal.
5. Not run: the Android branch is core code shared with the plugin and unchanged; it was not exercised from VS Code.

Automated: `PushPayloadTest` (core); the daemon test of defaults, save, read back and refusals (daemon 70/0);
`push.test.ts` (vitest 223/0); the integration check of the presets and the scheme refusal (20/0).

## Gaps, risks, open questions

- **Presets not shared between IDEs**: both use core `PushService.presets()`, but through each host's store:
  JetBrains keeps them in the IDE's workspace storage, VS Code in the daemon's project state file. Moving both to
  `.dockside/push-presets.json` would share them; decide whether that is wanted (it would also put them in the
  user's repository unless `.dockside` is ignored).
- **The preview label goes stale after the restart**: after "Allow and Send" relaunches the app, the device view
  still reads "Preview: NotifyLab" while the app is back on its home screen. This belongs to the preview feature.
- **Restarting the simulator** to grant the notification permission affects the device view and Metro connection;
  the device and run documents must handle a device that goes away and comes back.
- **Physical Android phones** are not covered by the JetBrains feature beyond the `adb` system notification; same
  here.
