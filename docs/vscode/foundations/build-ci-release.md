# Build, CI and release

**Phase:** P0 · **Status:** in progress (`vscode.yml` runs the tests and builds a signed darwin-arm64 VSIX on
every push; nothing releases or publishes the extension yet)

## Goal

Build, test and publish the VS Code extension from the same repository and the same commits as the JetBrains
plugin: a `vscode/` package next to `plugin/`, CI that builds both and runs the tests (none run in CI today),
platform-specific VSIX files, and releases to the VS Code Marketplace and Open VSX that follow the repository's
conventional commits.

## JetBrains reference

- `.github/workflows/plugin.yml`: on every push to `main`, on `macos-latest` (Temurin JDK 25, Node 22, Gradle):
  `:plugin:signPlugin` when the signing secrets exist, else `:plugin:buildPlugin`; checks the ZIP holds
  `dockside/bin/dockside-sim-helper` and `runtime/dockside-runtime.js`; uploads the ZIP as an artifact (30 days);
  replaces the "Latest plugin build" pre-release (`plugin-latest`); creates a release per version
  (`dockside-plugin@<version>`) with notes from `plugin.xml`'s change notes
  (`.github/scripts/plugin-change-notes.py`). It runs no tests.
- `.github/workflows/marketplace.yml`: by hand; uploads a release's ZIP to the JetBrains Marketplace with
  `PUBLISH_TOKEN`; the channel comes from the version (`1.2.0-beta.1` → `beta`).
- `.github/workflows/github-packages.yml`: on tags `dockside-mcp@*` and `dockside-preview@*`, publishes the npm
  packages to GitHub Packages and makes a release with the changelog section
  (`.github/scripts/changelog-section.py`).
- `.github/workflows/website.yml`: the landing page.
- `packages/mcp/.release-it.json`, `packages/preview/.release-it.json`: release-it with
  `@release-it/conventional-changelog` (preset `conventionalcommits`), tag `<package>@${version}`, commit
  `chore(<scope>): release <package> ${version}`, commits counted in the package's folder only, `CHANGELOG.md`
  per package, hooks (`npm run typecheck`, `npm test`, `npm run build`).
- `plugin/build.gradle.kts`: `buildSimHelper`, `signSimHelper`, `notarizeSimHelper`, `buildRuntimeJs`.
- `gradle.properties`: `pluginVersion` is the plugin's version.

## Core work

- Gradle: `:core:test`, `:daemon:test`, `:daemon:generateProtocolTypes`, `:daemon:bundle -Ptarget=<target>`
  (jlink runtime, jars, AppCDS archive; [daemon-packaging.md](daemon-packaging.md)),
  `:daemon:signDaemonRuntime`, `:daemon:notarizeDaemon`.
- `:daemon:bundle` copies `signSimHelper`'s output for darwin targets, so the helper is built and signed once
  for both IDEs.

## VS Code surface

### The `vscode/` package

```
vscode/
  package.json           extension manifest and npm scripts
  tsconfig.json
  esbuild.mjs            two builds: extension (node, cjs, `vscode` external) and webviews (browser)
  src/                   extension host code
  webview/               React sources
  media/                 built webview assets, icons
  test/                  unit (vitest) and integration (`test/integration/run.mjs` with @vscode/test-electron)
  scripts/package.mjs    the platform-specific VSIX of the machine's target (`npm run package`)
  .release-it.json       (not yet)
  CHANGELOG.md           (not yet)
```

npm scripts: `generate`, `build`, `watch`, `typecheck`, `test` (vitest), `test:integration` (`run.mjs`),
`package` (`scripts/package.mjs`: the daemon bundle, then `vsce package --no-dependencies --target <host target>`, see
[daemon-packaging.md](daemon-packaging.md)). No `lint`: no npm package here
uses ESLint. Versions of shared dev tools match the repository's other packages
(`esbuild` 0.25.10, `typescript` 5.9.3, `vitest` 3.2.4, `release-it` 21.1.2,
`@release-it/conventional-changelog` 12.0.2, from `packages/mcp/package.json`).

### CI: `.github/workflows/vscode.yml` (new)

On pushes to `main` and on pull requests touching `core/`, `daemon/`, `vscode/`, `sim-helper/`, `runtime-js/`:

1. `test` job on `macos-latest`: JDK 25, Node 22, Gradle; `./gradlew :core:test :daemon:test
   :plugin:test`; `:daemon:generateProtocolTypes` then `git diff --exit-code vscode/src/protocol`;
   `npm ci && npm run typecheck && npm test` in `vscode/`, `runtime-js/` and `packages/mcp/`;
   `npm run test:integration` in `vscode/` (VS Code downloaded by `@vscode/test-electron`).
2. `package` job for `darwin-arm64` only (Apple silicon only: no Intel Macs, no Linux or Windows for now): `:daemon:bundle`,
   signing and notarization when the secrets exist (ad hoc otherwise), `npm run package`; checks each VSIX
   holds `daemon/runtime/bin/java`, `daemon/lib/`, the AppCDS archive and, on darwin, `bin/dockside-sim-helper`;
   uploads the VSIX files as artifacts (30 days).
3. On `main`: replaces a "Latest VS Code build" pre-release (tag `vscode-latest`) with the VSIX files, like
   `plugin-latest`.

`plugin.yml` keeps building the plugin. Its ZIP check looks for the helper and the runtime JS; a check that no
gRPC, coroutines or serialization jar came in from `core` ([core-extraction.md](core-extraction.md)) is not
added yet.

### Versions and releases

- The extension has its own version in `vscode/package.json`, released with release-it like the npm packages:
  `vscode/.release-it.json` with tag `dockside-vscode@${version}`, commit
  `chore(vscode): release dockside-vscode ${version}`, `commitsPath` `.` (plus `../core` and `../daemon`, see
  gaps), `npm.publish: false`, `github.release: false`, hooks `npm run typecheck`, `npm test`.
- Conventional commit scopes: `vscode`, `core`, `daemon` join the ones already in the history (for example `build`,
  `ci`, `website`, `readme`, `repo`, and `mcp` in release commits). A `feat(core)` or `fix(core)` reaches both IDEs' changelogs.
- On a `dockside-vscode@*` tag, a workflow builds the VSIX files for every target and attaches them to a GitHub
  release with the changelog section (`changelog-section.py`).

### Publishing (by hand, like `marketplace.yml`)

`.github/workflows/vscode-marketplace.yml` (new), `workflow_dispatch` with the release tag:

1. Downloads the VSIX files of the release.
2. VS Code Marketplace: `vsce publish --packagePath <file>` for each target, token `VSCE_PAT`. Verified with
   Context7: platform-specific VSIX with `vsce package --target` and `vsce publish --packagePath`.
3. Open VSX: `ovsx publish --packagePath <file>` for each target, token `OVSX_PAT`.
4. A summary of both answers on the run's page.

## Sub-features

- [x] **`vscode/` scaffold** with the scripts above (done: `package.json`, `esbuild.mjs`, `tsconfig.json`, `vitest.config.mts`, `test/integration/run.mjs`; no ESLint, as in the other packages).
  - core: none.
  - protocol: none.
  - extension: `package.json`, esbuild config, TypeScript.
  - test: `npm run build` produces `dist/extension.js` and `media/webview.js`.
- [ ] **Gradle tasks for core and daemon** listed under Core work. Done: `:core:test`, `:daemon:test`,
  `:daemon:generateProtocolTypes`, `:daemon:installDist`, `:daemon:bundle` (with `checkNotices`,
  `checkRuntimeModules`, `jlinkRuntime`, `trainClassArchive`). Developer ID signing is part of
  `stageBundle` and notarization part of `npm run package` (see [daemon-packaging.md](daemon-packaging.md)).
  - core: `:core:test`.
  - protocol: `:daemon:generateProtocolTypes`.
  - extension: none.
  - test: `./gradlew :daemon:bundle -Ptarget=darwin-arm64` on a Mac gives a runnable daemon.
- [x] **CI test job** (the first CI that runs tests in this repository) (done: the `test` job in `vscode.yml` runs
  `:core:test`, `:daemon:test` and `:plugin:test` with `--continue`, the protocol types check, and the type checks
  and unit tests of `runtime-js`, `packages/mcp` and `vscode`; it runs `npm ci` in `examples/expo-app` too, which
  `ProjectHealthTest` reads. Its first runs found tests that relied on a fast machine and three real races, fixed
  (replay frames cleared by a late collector, requests answered before `daemon.hello`'s events started, a Styles
  selection dropped on the first tree value). Green from run 48695323970 to 48699268199. Since run 48700505020,
  with the plugin unchanged, the plugin's `IntellijEditorsTest` fails: after an edit's save, the file on disk holds
  the old text written over the new. Not looked into yet. The integration tests run in their own `integration` job,
  see [testing.md](testing.md).)
  - test: a failing unit test in any of `core`, `daemon`, `plugin`, `vscode`, `runtime-js`, `packages/mcp`
    fails the job.
- [ ] **CI package job** with the VSIX checks and the `vscode-latest` pre-release. Done: the `package` job builds
  the darwin-arm64 VSIX with `npm run package`, signed with the Developer ID from the repository secrets (a
  keychain of the run only), and uploads it; green on every run so far. On `main` and on runs started by hand it
  is notarized too, with an App Store Connect API key from the secrets ([daemon-packaging.md](daemon-packaging.md)):
  run 48766415809, accepted in 86 seconds. Missing: the `vscode-latest` pre-release, which only a push to `main`
  makes.
  - test: the VSIX from the pre-release installs with "Install from VSIX…" and starts on a clean Mac.
- [ ] **release-it for `vscode/`** and the tag workflow (missing: no `vscode/.release-it.json`, no `release` scripts).
  - test: `npm run release:dry` in `vscode/` lists the expected commits and next version.
- [ ] **Marketplace and Open VSX publishing** by hand (missing: no `vscode-marketplace.yml`, no `vsce publish` or `ovsx`).
  - test: the first version published to both, then installed from each store.

## Depends on

- [daemon-packaging.md](daemon-packaging.md), [daemon-protocol.md](daemon-protocol.md),
  [testing.md](testing.md), [core-extraction.md](core-extraction.md).

## Acceptance

- A push to `main` changing `core/` runs the plugin build, the VS Code tests and the VSIX packaging; both
  "Latest" pre-releases update.
- `vscode-marketplace.yml` on a `dockside-vscode@*` tag publishes the darwin VSIX files to both stores, and
  installing Dockside from the VS Code Extensions view on a Mac gets the right one for its CPU.

## Gaps, risks, open questions

- `ovsx publish` options (`--packagePath`, targets) are not checked with Context7.
- Pre-release channels: the plugin uses `-beta.N` versions for a Marketplace channel. The VS Code Marketplace
  uses `vsce publish --pre-release` with plain `major.minor.patch` versions instead (not checked with
  Context7). The VS Code version scheme must follow that.
- release-it counts commits only in the package folder (`commitsPath`). The extension also changes when `core`
  or `daemon` change; whether `commitsPath` and `gitRawCommitsOpts.path` accept several folders is not verified.
  Fallback: a small script that adds those commits.
- Publisher id and extension name are both `dockside` in `vscode/package.json`; the store icon is not chosen yet.
- macOS runners and notarization add minutes to every build: CI notarizes on `main` and on runs started by hand,
  not on other pushes or pull requests. Tags have no workflow yet (see release-it above).
