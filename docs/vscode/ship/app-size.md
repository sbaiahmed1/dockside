# App size

**Phase:** P4 · **Status:** done

## Goal

In VS Code, the Release view's App Size tab breaks a built app (APK, AAB, IPA, `.app` or `.xcarchive`) down by
category: executable, frameworks, native libraries per ABI, dex code, JavaScript bundle, asset catalog, assets,
resources, resource bundles, localizations, signature. Each category lists its largest files, compressed (about
the download) and uncompressed (about the install). Facts (version, minimum iOS, architectures, ABIs, Hermes
bytecode or plain JavaScript), notes (development or simulator build, several ABIs in one APK, images over
300 KB) and, for an AAB, about what Google Play sends one arm64 phone. Each report is kept in `.dockside/size`
so the next one shows what grew. This is the JetBrains Release tab → App Size (`docs/plugin-roadmap-2.md`,
item 16). The analysis is already pure Kotlin.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/release/AppSize.kt` (`AppSize.Kind`, `Item`, `Category`,
  `Report`, `kindOf`, `analyze`, `deflatedSize`, `findBuilds`, `format`); it uses
  `plugin/src/main/kotlin/dev/dockside/util/Cli.kt` and `release/Plist.kt`, `release/AppFiles.kt`.
- Kotlin (IDE-bound): `plugin/src/main/kotlin/dev/dockside/release/ReleaseService.kt` → `analyzeSize(file)`
  (history in `.dockside/size/{ios,android}.json`, last 10 `Snapshot`s, compares with the previous report of
  another build), `builds()`, `size` StateFlow.
- UI: `plugin/src/main/kotlin/dev/dockside/ui/ReleasePanel.kt` → `SizeView`: actions **Analyze Build…** (file
  chooser that accepts files and folders, starting at the project root), **Recent Builds** (popup of
  `findBuilds`, paths shown relative to the project or with `~`), **Analyze Again**; a tree table of categories →
  items (first 200, then "N more…"), share of the total, delta per category since the previous report; a header
  with name, kind, sizes, download estimate, delta and facts; a notes pane.
- MCP: `rn_app_size` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/release/ReleaseChecksTest.kt` (APK, AAB, IPA, .app cases).

## Core work

- `AppSize.kt` moves to `core` as it is (with `util/Cli.kt`).
- `ReleaseService.analyzeSize` and `builds` become `AppSizeHistory` in `core`: the history file is under
  `DocksideContext.dataDir` (`.dockside/size/<platform>.json`), the same file the JetBrains plugin writes, so both
  IDEs share history on one checkout. The `@Serializable Snapshot` format is unchanged.
- `Report.file` (a `File`) is sent as a path; `facts` (pairs) as `[{ name, value }]`.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `appSize.builds` | request | `{}` → `{ builds: [{ path, kind, modified }] }` (newest first) |
| `appSize.analyze` | request | `{ path }` → `{ report: Report, previous: Snapshot \| null }` |
| `appSize/result` | event | the same result (MCP runs update the view too) |
| `release/status` | event | `{ text }` ("Reading app-release.aab…") |

`Report` = `{ path, kind: "apk" \| "aab" \| "ipa" \| "app" \| "xcarchive", kindLabel, compressed, raw, download?, categories: [{ name, compressed, raw, items: [{ path, compressed, raw }] }], notes: string[], facts: [{ name, value }] }`.
`Snapshot` = `{ file, time, compressed, raw, categories: { [name]: bytes } }`.

Large reports: a category can hold thousands of items. The daemon sends them all (as today the model holds them
all); the webview shows the first 200 per category and a "N more…" row, as the Swing tree does.

## VS Code surface

- Release webview view, **App Size** tab: header, tree table (webview kit's virtualized tree, see
  `foundations/webview-ui.md`), notes list.
- Commands: `dockside.analyzeAppSize` (**Analyze Build…**), `dockside.appSizeRecentBuilds` (**Recent Builds**, a
  QuickPick of `appSize.builds` with relative paths), `dockside.analyzeAppSizeAgain`.
- File choice: `vscode.window.showOpenDialog({ canSelectFiles: true, canSelectFolders: true, defaultUri: root,
  filters: { Apps: ["apk", "aab", "ipa", "app", "xcarchive"] } })`. On macOS `.app` and `.xcarchive` are folders
  (packages) and must be selectable; see open questions.
- Explorer context menu on `*.apk`, `*.aab`, `*.ipa` files: "Dockside: Analyze App Size" (`explorer/context`
  with a `resourceExtname` `when` clause).

## Sub-features

- [x] **Analyze a chosen build** (done: `appSize.analyze`; by hand the simulator `.app` and the development APK;
      integration check on a `.app` folder and on `Info.plist`, which gives the error): APK, AAB, IPA, `.app`, `.xcarchive`; an unknown file gives "X is not an APK,
      AAB, IPA, .app or .xcarchive."
  - core: `AppSize.analyze`, `kindOf`.
  - protocol: `appSize.analyze`; errors return a JSON-RPC error with the message.
  - extension: `dockside.analyzeAppSize`, open dialog; explorer context menu.
  - test: `ReleaseChecksTest.kt` on `core`; contract test on a small fixture APK.
- [x] **Recent Builds** (done: the QuickPick lists `expoapp.app` from DerivedData with a `~` path and
      `app-debug.apk` with a project-relative path, newest first): Gradle outputs, `ios/build`, DerivedData products for this project's workspace, Xcode
      archives with the app's product name, files in the root.
  - core: `AppSize.findBuilds` (reads `~/Library/Developer/Xcode/...`; nothing on Linux or Windows).
  - protocol: `appSize.builds`.
  - extension: QuickPick; "No build found: build the app, or choose a file." when empty.
  - test: unit test with a temporary folder layout.
- [x] **Categories and largest files** (done: `formatSize` ported to TS; the daemon sends at most 200 items per
      category and sums the rest into `more`), compressed and uncompressed, share of the total.
  - core: `Report.categories`; folders measured by deflating each file as a ZIP would (`deflatedSize`).
  - extension: tree table, sizes formatted the same way as `AppSize.format` (port the 4-line function to TS, or
    send formatted strings; decide in `foundations/daemon-protocol.md`).
  - test: webview unit test on a recorded report.
- [x] **Facts and notes** (done: by hand, the iOS facts line and the development and simulator notes; the APK's
      ABIs): version, minimum iOS, platform, architectures, ABIs, Hermes or plain JS; development
      and simulator builds, several ABIs in an APK, images over 300 KB.
  - core: unchanged.
  - extension: header line and notes list.
- [x] **AAB download estimate** (done in the header from `Report.download`; not tried on a real AAB, see
      acceptance results) for one arm64 phone.
  - core: `Report.download`.
  - extension: "about N downloaded" in the header.
- [x] **History and deltas** (done: core's `ReleaseService.analyzeSize`, unchanged; daemon test and integration
      check on a rebuild): compare with the previous report of the same platform (another build, or the same
      build's report before); keep the last 10.
  - core: `AppSizeHistory`, file format unchanged.
  - extension: delta per category and in the header ("+1.2 MB since app-release.apk").
  - test: core unit test: two analyses give a delta; re-analyzing the same build compares with the one before.
- [x] **Analyze Again** (done: reads the path from `appSize.get`, the daemon's last result, so it also follows
      a report started from MCP): same path, read again.
  - extension: remembers the last path in the view's state.
- [x] **MCP `rn_app_size`** (done for the view: `appSize/result` is sent from the service's `size` flow, so an
      MCP run updates the tab; the MCP server itself is [../agents/mcp.md](../agents/mcp.md)) through the same core call, updates the open view via `appSize/result`.

## Depends on

- [store-checks.md](store-checks.md): the Release view and `release/status`.
- [../foundations/core-extraction.md](../foundations/core-extraction.md) (`release/`, `util/Cli.kt`,
  `DocksideContext.dataDir`).
- [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md),
  [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) for the development builds Run makes (the first builds to analyze).

## Acceptance

On `examples/expo-app`:

1. Run the app on the Android emulator and the iOS simulator from VS Code (development builds).
2. Release → App Size → Recent Builds: the development APK and the simulator `.app` are listed. Analyze each:
   notes say development / simulator build.
3. Make release builds for the check (`./gradlew assembleRelease bundleRelease` in `android/` with arm64 and x86_64,
   a Release simulator app and an IPA from it). Analyze each: Hermes bytecode is reported in every release bundle;
   the AAB's arm64 download (about 20.5 MB) is far below the two-ABI APK (about 70.5 MB); the `.app`'s deflated
   estimate matches its IPA's ZIP size.
4. Analyze the APK a second time after a rebuild: the header and categories show deltas.
5. Open the same checkout in WebStorm: the App Size tab compares with the report VS Code wrote in `.dockside/size`.

## Settled during the work

- The methods live in the release domain (`ReleaseDomain.kt`) with their own `AppSizeProtocol`. Core needed no
  change: `ReleaseService.analyzeSize`, `builds()` and the `size` flow already held the history in
  `.dockside/size/<platform>.json`, so no `AppSizeHistory` class was made. The file is the one the JetBrains plugin
  writes.
- Added beyond the table: `appSize.get` (the last result), read when the tab is first shown and by Analyze Again.
- Errors come back as `{ error }` in the result, as for the other release methods, not as JSON-RPC errors: "X does
  not exist.", "X is not an APK, AAB, IPA, .app or .xcarchive.", or "X could not be read: …".
- **Payload size**: the daemon sends the first 200 items of each category and a `more` entry (count and summed
  sizes) for the rest, which the tab shows as "N more…". The rows are not fetched on expand, as in the plugin.
- **Formatting**: raw byte counts go over the wire; `AppSize.format` is ported to TS (`vscode/src/release/size.ts`)
  with its unit tests.
- On first show, the tab shows the last report, or else analyzes the newest build, as the plugin does; with no build
  it says "No build found: build the app (Run builds a development one), or choose a file."
- The Explorer context menu also covers `.app` and `.xcarchive` folders.
- The integration check puts the project's iOS size history back as it found it, so its `Shop.app` does not become
  the "previous" report of a real build.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "analyzes a built app and compares a rebuild with the previous
  report", with the setup checks): passed. A `.app` of 263 B, then 647 B after a rebuild, with the first report as
  `previous`, the event matching the result, and the error for a file that is not an app.
- **Daemon tests**: 63 of 63 pass, among them a 250-image APK (200 items sent, then `more`), the rebuild comparison
  and the error messages.
- **Unit tests**: 178 of 178 pass (format, rows with "N more…" and deltas, the size line, build paths and dates).
- **By hand** (VS Code 1.149.1, `examples/expo-app`):
  1. Not run again for this feature: the development builds from earlier Run work were used (the iPhone 17
     simulator's `expoapp.app` and `app-debug.apk`).
  2. The App Size tab analyzes the newest build when first shown: `expoapp.app` .app, 35.3 MB compressed ·
     170.0 MB uncompressed, "Version: 1.0.0 (1) · Minimum iOS: 16.4 · Platform: iphonesimulator · Architectures:
     arm64", Frameworks 21.2 MB (60.1 %), Executable (debug build) 11.0 MB; the notes say there is no JavaScript
     bundle (development build) and that it is a simulator build. Recent Builds lists both builds; the APK gives
     97.2 MB compressed · 140.2 MB uncompressed, "ABIs: arm64-v8a", native libraries, dex, resources and the
     development-build note. Expanding a category lists its files.
  3. Not done: release builds, the AAB download estimate and the IPA. The analysis is core's, covered by
     `ReleaseChecksTest`.
  4. Analyze Again on the same build gives no comparison, as expected. A rebuild's delta is covered by the
     integration check and the daemon test.
  5. Not done: WebStorm on the same checkout. The history file and its format are the plugin's.
  - Found and fixed by hand: category names shrank to nothing in a narrow view (the title now keeps its width, and
    the row scrolls); the integration check had left its `Shop.app` reports in the example's history.
  - Not tried: the native open dialog (Analyze Build…), which cannot be driven through the DevTools protocol, and
    the Explorer context menu.

## Gaps, risks, open questions

- **Choosing `.app` / `.xcarchive` folders**: VS Code's `OpenDialogOptions` notes that on Windows and Linux a
  dialog cannot select files and folders at once (a folder selector is shown). On macOS it can, but it is not
  verified that `filters` and package folders (`.app`) behave together; a fallback is two commands ("Analyze
  Build File…", "Analyze App Folder…").
- **Linux and Windows**: iOS builds are not produced there; `findBuilds` only finds Android outputs. Fine, but
  the QuickPick should say so.
- **Size of the payload**: settled, 200 items per category (see above).
- **Formatting**: settled, ported to TS.
- **Open dialog with packages**: the dialog accepts files and folders with the Apps filter; not checked by hand
  that a `.app` package can be picked on macOS.
