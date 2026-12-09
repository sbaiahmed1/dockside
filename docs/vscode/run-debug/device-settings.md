# Device settings

**Phase:** P2 · **Status:** done

## Goal

From VS Code the developer changes the simulator or emulator settings that the JetBrains *Device Settings* popup
changes: appearance, text size, increased contrast, a clean status bar, the app's language, the location (presets),
the app's runtime permissions, Face ID or fingerprint enrolment and scans, the device clipboard and opening a link.
On a cabled iPhone only links are offered. `DeviceSettingsService` (simctl, adb and sim-helper calls) comes from
`core` unchanged; the Kotlin UI DSL popup becomes a webview popover in the device view plus QuickPick commands.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`Appearance` LIGHT / DARK;
  `TextSize` *Extra small*, *Small*, *Default*, *Large*, *Extra large*, *Huge*, *Accessibility XL* (iOS content-size
  categories, Android font scales 0.85–2.0); `AppPermission` *Camera*, *Microphone*, *Photos*, *Location*, *Contacts*,
  *Calendar*, *Notifications*, *Motion*, *Reminders* (iOS service, Android permissions); `PermissionAction` GRANT /
  REVOKE / RESET; `setAppearance`, `setTextSize`, `setIncreaseContrast`, `setLocale`, `appLocale`, `resetLocale`,
  `setLocation` (Android: test GPS provider re-sent every 2 s, emulator GPS too), `setCleanStatusBar` (iOS
  `simctl status_bar override`, Android SystemUI demo mode), `setPermission` (iOS notifications through
  `setIosNotifications`), `biometricScan(match)`, `setBiometricEnrolled`, `pasteToDevice`, `openUrl` (warns once when
  another app also claims the scheme); also `displaySnapshot`, `restoreDisplay`, `setReduceMotion`,
  `setAnimationScale`, `setLargestDisplaySize`, `setLargestTextSize` used by the accessibility checks),
  `settings/AndroidFingerprint.kt`.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DeviceSettingsPopup.kt` (groups *Display*: Appearance segmented,
  Text size, *Increase contrast*, *Clean status bar (9:41, full battery)*; *Locale and location*: Language field
  (`en-US`) with *Apply*, Location presets *Paris*, *New York*, *Tokyo*, *San Francisco*; *Permissions*: permission
  and *Grant* / *Revoke* / *Reset*; *Face ID* or *Fingerprint*: *Enroll*, *Unenroll*, *Matching scan*, *Failing
  scan*; *Clipboard and links*: *Send clipboard to device*, *Open URL*; a physical iPhone shows links only, with a
  note), opened by the *Device Settings* action of `ui/DevicePanel.kt`.
- Helper: `sim-helper/Sources/HelperCore/NotificationSettings.swift` (`--notification-permission grant|deny|reset`).
- Tests today: `plugin/src/test/kotlin/dev/dockside/settings/DeviceSettingsIntegrationTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/device/ios/SimctlUrlSchemesTest.kt`.

## Core work

- `DeviceSettingsService` loses `@Service`; it already uses only `Cli`, `Adb`, `DeviceManager`, `AppRunner` and
  `SimHelper`. Failure notifications become request errors.
- The location presets move from the popup into core (a `LocationPreset` list) so the extension and the MCP server
  share them.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `deviceSettings.capabilities` | request | `{}` → `{ platform, physicalIos: boolean, androidPhone: boolean, biometricName: "Face ID"\|"Fingerprint", locationPresets: { name, latitude, longitude }[], textSizes: { id, label }[], permissions: { id, label }[] }` |
| `deviceSettings.setAppearance` | request | `{ appearance: "LIGHT"\|"DARK" }` → `{}` |
| `deviceSettings.setTextSize` | request | `{ size: "XS"\|"S"\|"M"\|"L"\|"XL"\|"XXL"\|"A11Y" }` → `{}` |
| `deviceSettings.setIncreaseContrast` | request | `{ on: boolean }` → `{}` |
| `deviceSettings.setCleanStatusBar` | request | `{ on: boolean }` → `{}` |
| `deviceSettings.setLocale` | request | `{ locale: string }` → `{}` (the app restarts) |
| `deviceSettings.resetLocale` | request | `{}` → `{}` |
| `deviceSettings.setLocation` | request | `{ latitude: number, longitude: number }` → `{}` |
| `deviceSettings.setPermission` | request | `{ permission: "CAMERA"\|…\|"REMINDERS", action: "GRANT"\|"REVOKE"\|"RESET" }` → `{}` |
| `deviceSettings.setBiometricEnrolled` | request | `{ enrolled: boolean }` → `{}` |
| `deviceSettings.biometricScan` | request | `{ match: boolean }` → `{}` |
| `deviceSettings.paste` | request | `{ text: string }` → `{}` |
| `deviceSettings.openUrl` | request | `{ url: string }` → `{}` |

## VS Code surface

- *Device Settings* button in the device view toolbar opens a popover inside the webview with the same groups as the
  popup; the extension supplies the host clipboard for *Send clipboard to device* (`vscode.env.clipboard.readText`).
- Commands for keyboard users, each a QuickPick: `dockside.setAppearance`, `dockside.setTextSize`,
  `dockside.setLocale` (InputBox, default `en-US`), `dockside.setLocation` (presets + "Custom…" InputBox
  `lat,lon`), `dockside.setPermission` (permission, then action), `dockside.biometrics` (Enroll / Unenroll / Matching
  scan / Failing scan), `dockside.toggleCleanStatusBar`, `dockside.toggleIncreaseContrast`,
  `dockside.sendClipboardToDevice`, `dockside.openUrlOnDevice`.
- Errors: `showWarningMessage("Could not change <what>", detail)`, as the popup's notification.

## Sub-features

- [x] **Appearance**: light / dark.
  - core: `setAppearance`.
  - protocol: `deviceSettings.setAppearance`.
  - extension: segmented control; `dockside.setAppearance`.
  - test: `DeviceSettingsIntegrationTest` on `core`; manual on both.
  - done: Light / Dark segmented control in the popover; `dockside.setAppearance [LIGHT|DARK]`. The integration check flips it and reads it back (`simctl ui appearance`, `cmd uimode night`), then restores it.
- [x] **Text size**: seven steps.
  - core: `setTextSize`.
  - protocol: `deviceSettings.setTextSize`.
  - extension: select; QuickPick.
  - test: manual.
  - done: select in the popover (ids XS…A11Y from `capabilities.textSizes`); `dockside.setTextSize [id]`.
- [x] **Increase contrast**.
  - core: `setIncreaseContrast`.
  - protocol: `deviceSettings.setIncreaseContrast`.
  - extension: checkbox; toggle command.
  - test: manual.
  - done: iOS only, as the popup (core refuses it on Android): the checkbox shows on iOS, the command is in the palette only with `dockside.platform == ios` and says so elsewhere.
- [x] **Clean status bar**: 9:41, full battery and signal.
  - core: `setCleanStatusBar`.
  - protocol: `deviceSettings.setCleanStatusBar`.
  - extension: checkbox; toggle command.
  - test: manual (screenshot shows 9:41).
  - done: checkbox; `dockside.toggleCleanStatusBar [on]`. Seen by hand on iPhone 17: 09:41, full signal and battery.
- [x] **Locale**: the app's language, applied by restarting the app; reset to follow the system.
  - core: `setLocale`, `appLocale`, `resetLocale`.
  - protocol: `deviceSettings.setLocale`, `deviceSettings.resetLocale`.
  - extension: text field + Apply; InputBox.
  - test: manual with `fr-FR` on the example app's i18n screen (`examples/expo-app/src/lab/i18n`).
  - done: Language field (`en-US`) with Apply and Reset; `dockside.setLocale [tag]` (InputBox, tag validated in the extension and the daemon), `dockside.resetLocale`. Not yet tried by hand with `fr-FR`.
- [x] **Location presets**: Paris, New York, Tokyo, San Francisco, and a custom position.
  - core: `setLocation`; presets list in core.
  - protocol: `deviceSettings.setLocation`, presets in `deviceSettings.capabilities`.
  - extension: select; QuickPick with Custom.
  - test: manual: Maps or the app's location screen shows the city.
  - done: `DeviceSettingsService.LOCATION_PRESETS` in core (the plugin popup uses it too); select with Custom…; `dockside.setLocation [lat, lon]` (presets, then an InputBox `lat, lon`). The daemon refuses positions out of range.
- [x] **Permissions**: nine permissions × grant / revoke / reset; iOS notifications through sim-helper.
  - core: `setPermission`.
  - protocol: `deviceSettings.setPermission`.
  - extension: permission select + three buttons; two-step QuickPick.
  - test: `DeviceSettingsIntegrationTest`.
  - done: permission select with Grant / Revoke / Reset; `dockside.setPermission [id, action]`. A permission change ends the app's process on both platforms (simctl privacy, pm revoke): the integration check runs the app again after it. On Android it reads `granted=true` back from `dumpsys package`.
- [x] **Face ID / fingerprint**: enrol, unenrol, matching and failing scan; not on Android phones or iPhones.
  - core: `setBiometricEnrolled`, `biometricScan`, `AndroidFingerprint`.
  - protocol: `deviceSettings.setBiometricEnrolled`, `deviceSettings.biometricScan`.
  - extension: four buttons; QuickPick.
  - test: manual with an app asking for biometrics (none in the example app; see open questions).
  - done: four buttons, hidden on an Android phone; `dockside.biometrics [enroll|unenroll|match|fail]`. Not tried against an app waiting for biometrics (none in the example app).
- [x] **Clipboard**: send the Mac clipboard's text to the device.
  - core: `pasteToDevice`.
  - protocol: `deviceSettings.paste`.
  - extension: reads `vscode.env.clipboard`.
  - test: manual: paste into a text field on the device.
  - done: *Send clipboard to device* runs `dockside.sendClipboardToDevice`, which reads `vscode.env.clipboard` (the webview cannot) and sends `deviceSettings.paste`.
- [x] **Open link**: any URL on the device, with the warning when another app claims the scheme.
  - core: `openUrl`, `warnAboutOtherApps`.
  - protocol: `deviceSettings.openUrl`; the warning as `ui/notify`.
  - extension: text field + Open; `dockside.openUrlOnDevice`.
  - test: `SimctlUrlSchemesTest`; manual.
  - done: URL field with Open; `dockside.openUrlOnDevice [url]`; the warning comes as the daemon's `ui/notify`. Integration check on Android: `expoapp://explore` lands on `/explore`.

## Progress notes

- The popover (`webview/device/DeviceSettingsPopover.tsx`) opens from the gear in the app toolbar, over the device
  view, and closes on Escape or a click outside. Each control runs the matching command with its value, so the
  popover and the Command Palette share one path, and a failure is one warning (`Could not change <what>`).
- `dockside.deviceSettings` (*Device Settings…*) lists every setting for keyboard users.
- The settings are not read back (as in the plugin): the popover remembers what was chosen per device while the page
  lives, and the toggle commands remember the last value per device.
- `deviceSettings.capabilities` also gives `deviceId` and `deviceName`; with no running device `platform` is absent
  and the popover says to start one.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md).
- [device.md](device.md) (selected device), [run.md](run.md) (app identity for permissions and locale).

## Acceptance

On `examples/expo-app`, iOS simulator then Android emulator, app running:

1. Device Settings → Dark: the app turns dark. Text size Huge: text grows. Contrast and clean status bar change the
   screen as expected (status bar 9:41).
2. Language `fr-FR` → Apply: the app restarts in French where it has translations.
3. Location Tokyo: a location-reading screen (or Maps) shows Tokyo.
4. Permissions: Camera → Revoke, then Grant; the system settings for the app reflect it.
5. iOS: Enroll, Matching scan, Failing scan reach an app waiting for Face ID. Android emulator: the same with the
   fingerprint.
6. Copy text on the Mac, *Send clipboard to device*, long-press a text field, Paste.
7. Open URL `expoapp://explore`: the app opens Explore.
8. The same commands from the Command Palette work without the device view open.

## Acceptance results

- iOS (iPhone 17) and Android (Medium_Phone_API_37.0): the integration check *changes the device settings through
  the commands, and puts them back* passes on both (appearance read back, clean status bar, contrast on iOS, Tokyo,
  Camera grant and reset, clipboard, a bad language tag refused; on Android the deep link and `granted=true`).
- By hand on iPhone 17 in VS Code 1.149: popover layout, Dark and Clean status bar applied (09:41, full battery).
- Not yet checked: 2 (language restart with `fr-FR`) and 5 (biometrics reaching an app).

## Gaps, risks, open questions

- The example app has no biometric prompt; step 5 needs a small lab screen (`expo-local-authentication`) or another
  app. To decide whether to add one to `examples/expo-app`.
- A popover inside the webview versus a separate webview panel: the popover keeps the device visible while settings
  change, which the JetBrains popup also does.
- Reading current values (today the popup does not read them either, except the app locale): leave as is.
