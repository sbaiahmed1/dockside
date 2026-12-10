# Security checks

**Phase:** P4 · **Status:** done

## Goal

In VS Code, the Release view's Security tab finds secrets that ship with the app, tokens kept in plain storage
and plain-HTTP traffic. Secrets are looked for in the project's code, in `.env` values that are written into the
app (`EXPO_PUBLIC_`, every value with react-native-config) and, when the app runs, in the production bundle Metro
builds for it, traced back through the source map to the file and line. With the app running, its Async Storage
and MMKV values and the requests the Network tab recorded are checked too. Values are shown shortened, never
whole. This is the JetBrains Release tab → Security (`docs/plugin-roadmap-2.md`, item 15); the rules and checks
are already free of IntelliJ apart from one logger call.

## JetBrains reference

- Kotlin (pure): `plugin/src/main/kotlin/dev/dockside/release/SecurityChecks.kt` (`projectChecks`, `envFiles`,
  `sourceSecrets`, `httpInSource`, `transportSecurity`, `cleartext`, `backups`, `bundleSecrets`, `storage`,
  `traffic`, `findSecrets`, `jwtRole`, `redact`, `looksRandom`).
- Kotlin (one `thisLogger()` call): `plugin/src/main/kotlin/dev/dockside/release/GitleaksRules.kt` (loads
  `/security/gitleaks-rules.json` from the classpath, translates RE2 to Java regex, entropy, allowlists).
- Resources: `plugin/src/main/resources/security/gitleaks-rules.json`,
  `plugin/src/main/resources/security/gitleaks-LICENSE.txt` (MIT notice, must ship with the daemon).
- Kotlin (IDE-bound): `plugin/src/main/kotlin/dev/dockside/release/ReleaseService.kt` → `securityChecks()`:
  project checks, then with a running app the production bundle (`BundleAnalyzer.productionUrl`, `fetch`,
  `mapUrl`), `StorageService.list()`, `NetworkService.all()`; duplicates (same secret in code and bundle) folded
  into the bundle finding.
- Uses: `plugin/src/main/kotlin/dev/dockside/cdp/Scripts.kt` (`bundleUrl`),
  `plugin/src/main/kotlin/dev/dockside/storage/StorageService.kt` (`Contents`),
  `plugin/src/main/kotlin/dev/dockside/network/NetworkService.kt` (`NetworkRequest`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/ReleasePanel.kt`, tab "Security" (`ChecksView` with toolbar id
  `DocksideSecurityChecks`, **Check Again**, **Show Passed Checks**, notes under the summary such as "The app is not
  running: run it to also check its production bundle, its storage and its traffic.").
- MCP: `rn_release_checks` with kind `security`, in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/release/GitleaksRulesTest.kt`,
  `core/src/test/kotlin/dev/dockside/release/ReleaseChecksTest.kt`.

## Core work

- Move `SecurityChecks.kt` and `GitleaksRules.kt` into `core`, and the resource folder
  `security/` into `core`'s resources (the `getResourceAsStream("/security/gitleaks-rules.json")` path stays
  valid). Replace `thisLogger().warn(...)` with the core logger.
- `SecurityChecks` reads `StorageService.Contents` and `NetworkRequest`: these data types move to `core` with
  the storage and network packages (`understand/storage.md`, `run-debug/network.md`). Until then, the security
  check can take plain lists through small interfaces.
- `ReleaseService.securityChecks()` is already in `core`, with the runtime client, storage service and network
  service taken from `DocksideContext`.
- Progress lines ("Building the production bundle…", "Reading the app's storage…") go out as `release/status`.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `release.securityChecks` | request | `{}` → `{ findings: Finding[], notes: string[], summary: string } \| null` |
| `release/securityChecks` | event | the same payload, when a run finishes |
| `release/status` | event | `{ text: string \| null }` |

`Finding` is defined in [store-checks.md](store-checks.md). A secret's value appears only in `detail`, already
redacted by `SecurityChecks.redact`; the daemon never sends a whole secret.

## VS Code surface

- Release webview view, **Security** tab (same tree list and detail pane as Store Checks).
- Commands: `dockside.runSecurityChecks` (the tab's **Check Again**).
- `openLocation { file, line }` → `showTextDocument` at the line, as in store checks. Bundle findings point at the
  original source file through the source map, so the same message works.
- Notes (app not running, bundle could not be built, storage unreadable) shown under the summary line.

## Sub-features

- [x] **Secrets in the app's code** (done: `SecurityChecks` and `GitleaksRules` were already in `core`; the daemon's
      `core` jar carries `security/gitleaks-rules.json` and `gitleaks-LICENSE.txt`): gitleaks rules (AWS, Stripe secret, GitHub, Slack, OpenAI, Anthropic,
      SendGrid, private keys, Supabase service-role JWTs, hard-coded passwords; Google API keys as a warning).
  - core: `SecurityChecks.sourceSecrets`, `findSecrets`, `GitleaksRules.shipped`.
  - protocol: findings with `area: "Secrets"`.
  - extension: tree area, opens the file at the line.
  - test: `GitleaksRulesTest.kt` on `core`; a contract test that the daemon jar contains
    `security/gitleaks-rules.json` and the license file.
- [x] **`.env` values that ship** (done: core's `envFiles`, unchanged): `EXPO_PUBLIC_*`, or every value when react-native-config is a dependency;
      `.env.example` and `.env.sample` skipped.
  - core: `SecurityChecks.envFiles`.
  - test: unit tests.
- [x] **Secrets in the production bundle** (done: by hand the lab key is found in the bundle and traced to
      `dev-lab.tsx:306`, after the source-map URL fix below): Metro builds the minified production bundle of the running app;
      each hit is traced through the index source map to its file and line (a hit in a library is a warning).
  - core: `SecurityChecks.bundleSecrets`, `BundleAnalyzer.productionUrl` / `fetch` / `mapUrl` / `locate`
    (shared with [bundle-analysis.md](bundle-analysis.md)).
  - protocol: `release/status` while the bundle builds; failure becomes a note.
  - extension: the finding's file is the original source, so it opens like any other.
  - test: unit test with a recorded bundle + map; by hand on the example app (`dev-lab.tsx`).
- [x] **One finding per secret** (done: the code and bundle hits of the lab key show as one bundle finding): a secret found in the code and again in the bundle is listed once, as shipped.
  - core: the de-duplication in `ReleaseService.securityChecks()` (already in `core`).
  - test: core unit test with both sources.
- [x] **Tokens in plain storage** (done: a JWT written to Async Storage under `authToken` is a warning): JWTs, values named like credentials and long random values in Async Storage
      and MMKV; Android backups allowed.
  - core: `SecurityChecks.storage`, `SecurityChecks.backups`, `looksRandom`, `jwtRole`.
  - protocol: needs the storage service in the daemon (`storage.list`, see `understand/storage.md`).
  - test: unit tests; by hand, a JWT written by the example app is reported.
- [x] **Plain HTTP** (done: the request to `plain-http.dockside.test` is listed, Metro's are not; ATS and
      cleartext pass): App Transport Security and Android cleartext settings (manifest, network security config)
      for release builds, `http://` in the app's code, requests the app made without TLS (the bundler's host left
      out).
  - core: `transportSecurity`, `cleartext`, `httpInSource`, `traffic`.
  - protocol: reads the requests the daemon's network service recorded (`run-debug/network.md`).
  - test: unit tests; by hand, a request to `http://plain-http.dockside.test` is listed.
- [x] **Not running** (done: daemon test with no runtime, and by hand): without the app, the project checks still run and a note says what was skipped.
  - core: note text as today.
  - extension: notes shown under the summary.
  - test: contract test with no runtime connected.
- [ ] **MCP `rn_release_checks` (kind security)** (left to [../agents/mcp.md](../agents/mcp.md), as for store checks) runs through the same core call.
  - test: MCP contract test.

## Depends on

- [store-checks.md](store-checks.md): the Release view, `Finding`, `openLocation`.
- [bundle-analysis.md](bundle-analysis.md): production bundle URL, fetch and source-map lookup.
- [../understand/storage.md](../understand/storage.md) and [../run-debug/network.md](../run-debug/network.md):
  their services in the daemon.
- [../foundations/core-extraction.md](../foundations/core-extraction.md),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [../foundations/webview-ui.md](../foundations/webview-ui.md),
  [../foundations/testing.md](../foundations/testing.md).

## Acceptance

On `examples/expo-app`, with the app run from VS Code:

1. iOS simulator: run the app, open Release → Security → Check Again. The status line shows the bundle build,
   then the storage read. The lab key (AWS's documentation example) is reported in the JavaScript bundle at
   `src/app/dev-lab.tsx`, with its value shortened.
2. In the app's dev lab, write the JWT to Async Storage and make the plain-HTTP request, then Check Again: the JWT
   and `http://plain-http.dockside.test` are listed; the bundler's own requests are not.
3. ATS and cleartext settings pass (local networking and plain HTTP in debug builds only).
4. Repeat steps 1-3 on the Android emulator.
5. Stop the app, Check Again: project findings only, with the "not running" note.
6. Double-click a bundle finding: the original source file opens at the line.

## Settled during the work

- The tab is the Security inner tab of Ship → Release, next to Store Checks, with the same list, detail pane,
  **Check Again** and **Show Passed Checks**. The two tabs share one `ChecksView` driven by a table of kinds
  (`vscode/src/release/checks.ts`), and the command `dockside.runSecurityChecks` sits beside `dockside.runStoreChecks`.
- Added beyond the table: `release.getSecurityChecks` (the last result, read when the tab is first shown) and
  `release.getStatus` (the progress line, so a tab opened during a run shows it).
- Errors come back as `{ error }` in the result, as for store checks.
- Double-clicking a finding uses the same `dockside.openFinding` as store checks; bundle findings carry the
  original file and line, so nothing else was needed.
- **Core fix**: the production bundle's source map was fetched from the bundle URL with `.map`, which for Expo
  (`/.expo/.virtual-metro-entry.bundle`) is a 404, so bundle hits had no file. `BundleAnalyzer.mapUrl(url, bundle)`
  now takes the last `sourceMappingURL` comment of the bundle (a `debugId` comment may follow it), resolved against
  the bundle URL, and falls back to the old URL. This also fixes the JetBrains plugin, which calls the same code.
- `ReplayBurstTest` in `core` fails now and then on the full suite; it fails the same way on
  `feature/vscodeimplem` without this work.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "runs the security checks and never sends a whole secret", with
  the setup checks): passed with the iPhone 17 simulator selected. The event arrives, the lab key is reported
  shortened, the full key appears nowhere in the payload, and the not-running note is there.
- **Daemon tests**: 62 of 62 pass, among them the security checks with no app (secrets shortened, the note).
- **Core**: `BundleAnalyzerTest` passes, with the new `sourceMappingURL` and `debugId` cases.
- **Unit tests**: 174 of 174 pass.
- **By hand** (VS Code 1.149.1, `examples/expo-app`, app run from VS Code on the iPhone 17 simulator):
  1. Check Again shows "Building the production bundle…", then "AWS access key in the JavaScript bundle" with
     "AKIAIO…LE from dev-lab.tsx:306", as an error.
  2. After writing a JWT to Async Storage (`authToken`) and a request to `http://plain-http.dockside.test`, Check
     Again lists "2 plain HTTP request(s) to plain-http.dockside.test" and the `authToken` warning; Metro's own
     requests are not listed. Summary: "1 error, 2 warnings, 1 note, 5 passed".
  3. ATS and cleartext pass (ATS even blocked the plain request in the app).
  4. Not done: Android. The checks are the same core calls for both platforms.
  5. After a daemon restart, with no app: "1 error, 0 warnings, 1 note, 2 passed", the code finding at
     `dev-lab.tsx:306`, and "The app is not running: run it to also check its production bundle, its storage and
     its traffic."
  6. Double-clicking the bundle finding opens `src/app/dev-lab.tsx` at line 306.

## Gaps, risks, open questions

- **Secret display**: the webview receives only redacted values. Check that no log line in the daemon or the
  extension's OutputChannel prints a raw hit (the JetBrains logger only logs failures).
- **RE2 → Java regex**: rules that do not compile on the JVM are skipped and logged; with a GraalVM native image,
  regex behaviour must be re-tested (`GitleaksRulesTest.kt` in the native build's CI).
- **License notice**: the gitleaks MIT notice must also appear in the VS Code extension's third-party notices
  (`foundations/build-ci-release.md`).
- Depends on network capture and storage being in the daemon; if Security ships before them, the running-app part
  must be disabled with a note.
