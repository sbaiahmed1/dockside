# App size

**Phase:** P4 · **Status:** not started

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

- [ ] **Analyze a chosen build**: APK, AAB, IPA, `.app`, `.xcarchive`; an unknown file gives "X is not an APK,
      AAB, IPA, .app or .xcarchive."
  - core: `AppSize.analyze`, `kindOf`.
  - protocol: `appSize.analyze`; errors return a JSON-RPC error with the message.
  - extension: `dockside.analyzeAppSize`, open dialog; explorer context menu.
  - test: `ReleaseChecksTest.kt` on `core`; contract test on a small fixture APK.
- [ ] **Recent Builds**: Gradle outputs, `ios/build`, DerivedData products for this project's workspace, Xcode
      archives with the app's product name, files in the root.
  - core: `AppSize.findBuilds` (reads `~/Library/Developer/Xcode/...`; nothing on Linux or Windows).
  - protocol: `appSize.builds`.
  - extension: QuickPick; "No build found: build the app, or choose a file." when empty.
  - test: unit test with a temporary folder layout.
- [ ] **Categories and largest files**, compressed and uncompressed, share of the total.
  - core: `Report.categories`; folders measured by deflating each file as a ZIP would (`deflatedSize`).
  - extension: tree table, sizes formatted the same way as `AppSize.format` (port the 4-line function to TS, or
    send formatted strings; decide in `foundations/daemon-protocol.md`).
  - test: webview unit test on a recorded report.
- [ ] **Facts and notes**: version, minimum iOS, platform, architectures, ABIs, Hermes or plain JS; development
      and simulator builds, several ABIs in an APK, images over 300 KB.
  - core: unchanged.
  - extension: header line and notes list.
- [ ] **AAB download estimate** for one arm64 phone.
  - core: `Report.download`.
  - extension: "about N downloaded" in the header.
- [ ] **History and deltas**: compare with the previous report of the same platform (another build, or the same
      build's report before); keep the last 10.
  - core: `AppSizeHistory`, file format unchanged.
  - extension: delta per category and in the header ("+1.2 MB since app-release.apk").
  - test: core unit test: two analyses give a delta; re-analyzing the same build compares with the one before.
- [ ] **Analyze Again**: same path, read again.
  - extension: remembers the last path in the view's state.
- [ ] **MCP `rn_app_size`** through the same core call, updates the open view via `appSize/result`.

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

## Gaps, risks, open questions

- **Choosing `.app` / `.xcarchive` folders**: VS Code's `OpenDialogOptions` notes that on Windows and Linux a
  dialog cannot select files and folders at once (a folder selector is shown). On macOS it can, but it is not
  verified that `filters` and package folders (`.app`) behave together; a fallback is two commands ("Analyze
  Build File…", "Analyze App Folder…").
- **Linux and Windows**: iOS builds are not produced there; `findBuilds` only finds Android outputs. Fine, but
  the QuickPick should say so.
- **Size of the payload**: a big IPA can have tens of thousands of items. Measure the JSON size; if needed, send
  only the top 200 items per category and fetch the rest on expand (`appSize.items { path, category }`).
- **Formatting** (`AppSize.format`, Locale.ROOT) duplicated in TS or sent formatted: decision open.
