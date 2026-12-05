# Store checks

**Phase:** P4 · **Status:** not started

## Goal

In VS Code, a Release view with a Store Checks tab reads the project (no device and no network needed) and lists
what App Store Connect and Google Play check when a build is submitted: the privacy manifest and its
required-reason APIs, permission texts, icons and launch screens, version numbers, iPad orientations, export
compliance, template bundle ids, the Android target SDK, debug-key release signing and Android permissions.
Findings are grouped by area, worst first, and each opens its file at the line. This is the same as the
JetBrains Release tab → Store Checks (`docs/plugin-roadmap-2.md`, item 14). All the checking logic is
already free of IntelliJ, so the work is mostly protocol and webview.

## JetBrains reference

- Kotlin (pure, no `com.intellij` import): `plugin/src/main/kotlin/dev/dockside/release/StoreChecks.kt`
  (`StoreChecks.check(root)`, `ios`, `android`, `shared`, `permissionTexts`, `privacyManifest`,
  `androidPermissions`, `imageFinding`, `jsUses`), `plugin/src/main/kotlin/dev/dockside/release/AppFiles.kt`
  (Info.plist, pbxproj build settings, Gradle values, AndroidManifest permissions, app.json values),
  `plugin/src/main/kotlin/dev/dockside/release/NativeCode.kt` (the libraries the app links: Podfile.lock
  pods, autolinking, Expo modules; their privacy manifests; API search),
  `plugin/src/main/kotlin/dev/dockside/release/Plist.kt`, `plugin/src/main/kotlin/dev/dockside/release/Finding.kt`
  (`Finding`, `Severity` ERROR / WARNING / INFO / OK, `Platform`, `sortedForDisplay()`, `summary()`).
- Kotlin (IDE-bound): `plugin/src/main/kotlin/dev/dockside/release/ReleaseService.kt` (`@Service`,
  `storeChecks()`, `store` StateFlow, finds the root through `AppRunner` / `RnProjectDetector`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/ReleasePanel.kt`: tab "Store Checks" (`ChecksView` with toolbar
  id `DocksideStoreChecks`), actions **Check Again** and **Show Passed Checks** (toggle), a tree of areas →
  findings (areas with an error or warning expanded), a detail pane (title, severity, platform, detail, file:line),
  double-click opens the file through `OpenFileDescriptor`. Registered as the "Release" tab in
  `plugin/src/main/kotlin/dev/dockside/ui/DocksideToolWindowFactory.kt`.
- MCP: `rn_release_checks` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/release/ReleaseChecksTest.kt`.

## Core work

- Move `release/StoreChecks.kt`, `AppFiles.kt`, `NativeCode.kt`, `Plist.kt` and `Finding.kt` into `core` as
  they are. Their only cross-package import is `dev.dockside.cdp.CdpClient` (for the shared `Json` instance),
  which moves to `core` earlier (see `foundations/core-extraction.md`).
- Split `ReleaseService` into a core `ReleaseChecks` class built on `DocksideContext` (project root, data dir,
  logger) instead of `Project` + `AppRunner.getInstance(project)`. The root comes from the context's current
  app (the one Run uses), falling back to project detection, as today.
- `Finding.file` is a `java.io.File`; the protocol sends it as an absolute path string, `line` stays 1-based
  (0 = unknown).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `release.storeChecks` | request | `{}` → `{ findings: Finding[], notes: string[], summary: string } \| null` (null: no React Native app) |
| `release/storeChecks` | event | the same `Checks` payload, sent when a check finishes (so a second window or the MCP tool's run updates the view) |
| `release/status` | event | `{ text: string \| null }` progress line, shared with security checks and app size |

`Finding` = `{ severity: "error" \| "warning" \| "info" \| "ok", area: string, platform: "ios" \| "android" \| "both", title: string, detail: string, file?: string, line: number }`.

## VS Code surface

- A **Release** webview view in the `dockside` views container with three tabs: Store Checks (this document),
  Security ([security-checks.md](security-checks.md)) and App Size ([app-size.md](app-size.md)). It uses the
  webview kit's tree list and detail pane (`foundations/webview-ui.md`).
- Commands: `dockside.runStoreChecks` (also the tab's **Check Again** button), `dockside.release.focus` (the
  built-in "focus view" command for the view).
- Webview → extension message `openLocation { file, line }`: the extension calls
  `vscode.window.showTextDocument(uri, { selection: new Range(line - 1, 0, line - 1, 0) })` in place of
  `OpenFileDescriptor`.
- Setting: none new. "Show passed checks" is a webview toggle kept in the view's state
  (`vscode.setState`), as the JetBrains toggle is not persisted either.
- Optional, later: publish errors and warnings that have a file and line as Diagnostics in a
  `dockside.release` `DiagnosticCollection`, so they show in the Problems view. Off by default (see open
  questions).

## Sub-features

- [ ] **Run the checks on the project**: the whole of `StoreChecks.check(root)` from VS Code.
  - core: `ReleaseChecks.store()` in `core`, the moved `StoreChecks` and helpers unchanged.
  - protocol: `release.storeChecks`, `release/storeChecks`, `release/status`.
  - extension: `dockside.runStoreChecks`; the Release view runs it the first time the tab is shown.
  - test: `ReleaseChecksTest.kt` keeps passing against `core`; a protocol contract test runs
    `release.storeChecks` on a fixture project and checks the JSON shape.
- [ ] **Privacy manifest (required-reason APIs)**: each category used (user defaults, file timestamps, boot
      time, disk space, keyboards), by which library and where, and whether the app's or the library's own
      manifest declares a reason (ITMS-91053).
  - core: `StoreChecks.privacyManifest`, `NativeCode.find`, `NativeCode.privacyManifests` (pure).
  - protocol: findings with `area: "Privacy manifest"`.
  - extension: rendered as a tree area; the detail shows the library and the file:line that uses the API.
  - test: fixture with a library that declares its own manifest (already in `ReleaseChecksTest.kt`).
- [ ] **Permission texts**: missing for an API the code uses (ITMS-90683), generic Expo defaults, present but
      never used.
  - core: `StoreChecks.permissionTexts`, `StoreChecks.weak`.
  - protocol / extension: area "Permission texts", opens Info.plist or app.json at the key.
  - test: existing unit tests; by hand on `examples/expo-app` (camera text, expo-location's generic texts).
- [ ] **Icons and launch screens**: 1024 App Store icon (size, transparency), Icon Composer icons, Android
      adaptive icon and monochrome layer, launch screens.
  - core: `StoreChecks.imageFinding` reads images with `javax.imageio`. The daemon runs with
    `java.awt.headless=true` (see `foundations/daemon-packaging.md`).
  - extension: a finding that points at an image opens it in VS Code's image preview (`vscode.open`).
  - test: unit tests; check the daemon's jlink or native-image build keeps the `java.desktop` ImageIO readers.
- [ ] **Versions**: formats, Info.plist against `MARKETING_VERSION`, iOS against Android, app.json against the
      native projects, EAS remote versions.
  - core: `StoreChecks.ios` / `android` / `shared`, `AppFiles.appBuildSettings`.
  - test: unit tests; on the example app, Info.plist 1.0.0 against the target's 1.0.
- [ ] **iOS settings**: iPad orientations, export compliance, template bundle ids.
  - core / test: as above, unit tests.
- [ ] **Android settings**: target SDK (36 for Google Play), release builds signed with the debug key,
      template package names.
  - core: `StoreChecks.android`, `AppFiles.androidSdk`, `AppFiles.gradleValue`.
  - test: unit tests; on the example app, debug-key release signing is found.
- [ ] **Android permissions**: declared but unused, added by a library, needing a Play Console declaration,
      `SYSTEM_ALERT_WINDOW` in release builds, `WRITE_EXTERNAL_STORAGE` past API 29, `tools:node="remove"`
      respected.
  - core: `StoreChecks.androidPermissions`, `AppFiles.permissions`.
  - test: unit tests; on the example app, CAMERA that no library uses and `SYSTEM_ALERT_WINDOW`.
- [ ] **Grouped, sorted list with a summary**: areas worst first, findings by severity, "3 errors, 2 warnings,
      5 passed" line, notes under it.
  - core: `sortedForDisplay()` and `summary()` run in the daemon so both IDEs show the same order and text.
  - extension: webview tree; areas with an error or warning start expanded; passed checks hidden unless the
    toggle is on.
  - test: webview unit test on a recorded payload (`foundations/testing.md`).
- [ ] **Open a finding in the editor**: double-click or Enter on a finding opens its file at the line.
  - extension: `openLocation` message → `showTextDocument` with a range; directories are ignored, as today.
  - test: `@vscode/test-electron` test that the active editor is the file at the expected line.
- [ ] **MCP tool `rn_release_checks`** keeps working when VS Code hosts the daemon.
  - core: the MCP tool calls `ReleaseChecks.store()` from `core` (see `agents/mcp.md`).
  - test: the MCP contract test lists the tool and runs it against the fixture project.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md): `release/*` and `cdp/CdpClient.kt`
  in `core`, `DocksideContext` in place of `Project`.
- [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md): request/event naming, path and line
  conventions.
- [../foundations/extension-shell.md](../foundations/extension-shell.md): views container, commands.
- [../foundations/webview-ui.md](../foundations/webview-ui.md): tree list, detail pane, `openLocation` message.
- [../foundations/testing.md](../foundations/testing.md).
- [../agents/mcp.md](../agents/mcp.md) for `rn_release_checks`.

## Acceptance

On `examples/expo-app`, opened in VS Code with the extension installed:

1. Open Dockside → Release → Store Checks. With no device booted, the checks still run (they read only the
   project).
2. The list shows at least: the camera permission text, the Android CAMERA permission that no library uses,
   expo-location's motion and background-location texts left at Expo's default, Info.plist's 1.0.0 against
   the target's 1.0, `SYSTEM_ALERT_WINDOW` in release, the debug-key release signing; the privacy manifest
   area passes (async-storage and MMKV file timestamps, expo-device boot time, all declared).
3. Double-click a finding: the file opens at that line.
4. Turn on "Show passed checks": passed areas appear, closed.
5. Run `rn_release_checks` from an MCP client connected to the VS Code instance: the same findings.
6. Compare the list with the JetBrains Release tab on the same checkout: same findings, same order, same summary.

The checks do not depend on the platform of the selected device; boot the iOS simulator and then the Android
emulator only to confirm the view does not change with the selected device.

## Gaps, risks, open questions

- **Diagnostics or not**: putting findings into the Problems view mixes store checks with lint results.
  Decide whether to offer it behind `dockside.release.showInProblems` (off by default).
- **Image reading in the daemon**: if the daemon ships as a GraalVM native image, ImageIO needs reflection
  config and AWT headless support; to be checked in `foundations/daemon-packaging.md`.
- **File changes**: JetBrains re-runs only on Check Again. A `FileSystemWatcher` on Info.plist, app.json and
  AndroidManifest.xml could mark the result as stale; not planned for parity.
- Not verified: that `showTextDocument` on an `.xml`/`.plist` file at a range scrolls the line into the middle
  of the editor as `OpenFileDescriptor.navigate` does (`TextEditorRevealType.InCenter` may be needed via
  `revealRange`).
