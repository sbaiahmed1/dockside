# Build, CI and release

**Phase:** P0 · **Status:** in progress (`vscode.yml` tests and builds a notarized darwin-arm64 VSIX; pushing a
`release/<version>` branch releases and publishes every package, `release.yml`; 0.4.0 is on the VS Code Marketplace)

## Goal

Build, test and publish the VS Code extension from the same repository and the same commits as the JetBrains
plugin: a `vscode/` package next to `plugin/`, CI that builds both and runs the tests (none run in CI today),
platform-specific VSIX files, and releases to the VS Code Marketplace and Open VSX that follow the repository's
conventional commits.

## JetBrains reference

- `.github/workflows/plugin.yml`: on every push to `main`, on `macos-latest` (Temurin JDK 25, Node 22, Gradle):
  `:plugin:signPlugin` when the signing secrets exist, else `:plugin:buildPlugin`; checks the ZIP holds
  `dockside/bin/dockside-sim-helper` and `runtime/dockside-runtime.js`; uploads the ZIP as an artifact (30 days).
  A push publishes nothing, so merges land without a release. A run started by hand on `main`, or by `release.yml`
  at a version's tag, replaces the "Latest plugin build" pre-release (`plugin-latest`); only the run at the tag
  creates the version's release (`dockside-plugin@<version>`) with notes from `plugin.xml`'s change notes
  (`.github/scripts/plugin-change-notes.py`). It runs no tests.
- `.github/workflows/marketplace.yml`: started by `release.yml`, or by hand; uploads a release's ZIP to the JetBrains Marketplace with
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
  scripts/release-commits.mjs  release-it's check that something to release changed (see Versions and releases)
  .release-it.json       release-it (`npm run release`, `npm run release:dry`)
  CHANGELOG.md           written by the first release; in the VSIX, for the Marketplace's Changelog tab
  media/icon.png         the store icon: the plugin's pluginIcon.svg at 256 px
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
3. On a run started by hand on `main`, or by `release.yml` at the version's tag: replaces a "Latest VS Code build"
   pre-release (tag `vscode-latest`) with the VSIX files, like `plugin-latest`. A push to `main` publishes nothing.

`plugin.yml` keeps building the plugin. Its ZIP check looks for the helper and the runtime JS; a check that no
gRPC, coroutines or serialization jar came in from `core` ([core-extraction.md](core-extraction.md)) is not
added yet.

### Versions and releases

- The extension has its own version in `vscode/package.json`, released with release-it like the npm packages:
  `vscode/.release-it.json` with tag `dockside-vscode@${version}`, commit
  `chore(vscode): release dockside-vscode ${version}`, `npm.publish: false`, `github.release: false`, hooks
  `npm run typecheck`, `npm test`. The changelog and the next version come from the commits in `vscode`, `core`,
  `daemon`, `runtime-js` and `sim-helper` (the plugin's `commitsOpts.path` and `gitRawCommitsOpts.path` take a
  list, given to `git log --`). release-it's own `git.commitsPath` takes one path, so `requireCommits` is off and
  `scripts/release-commits.mjs` (the first `before:init` hook) fails the release when none of those folders changed
  since the last `dockside-vscode@*` tag.
- Conventional commit scopes: `vscode`, `core`, `daemon` join the ones already in the history (for example `build`,
  `ci`, `website`, `readme`, `repo`, and `mcp` in release commits). A `feat(core)` or `fix(core)` reaches both IDEs' changelogs.
- On a `dockside-vscode@*` tag, `vscode.yml` runs the tests and builds the notarized darwin-arm64 VSIX, then makes
  the version's GitHub release (`Dockside for VS Code <version>`, not marked latest) with its changelog section
  (`changelog-section.py`) and the VSIX as `dockside-vscode-<version>-darwin-arm64.vsix`. It refuses a tag that
  does not match `vscode/package.json`, and a VSIX that is not notarized.

### Releasing every package at once

Pushing a branch `release/<version>` (`release/0.5.0`) releases the plugin, `dockside-mcp`, `dockside-preview` and
the extension at that version, from the branch's commit: `.github/workflows/release.yml`, an ubuntu job that waits
for the others.

1. **Prepare**, `.github/scripts/release-prepare.sh <version>`: refuses a version that is not `MAJOR.MINOR.PATCH`
   or is lower than a package's. For the plugin: `pluginVersion`, a section for the version at the top of
   `plugin.xml`'s change notes (`.github/scripts/plugin-release-notes.py`: kept when the branch already has one
   written by hand, otherwise the `feat` and `fix` subjects since the last `dockside-plugin@*` tag in `plugin`,
   `core`, `daemon`, `runtime-js`, `sim-helper`), the three version strings of `website/index.html`, one commit
   and the tag `dockside-plugin@<version>`. Then release-it in `packages/mcp`, `packages/preview` and `vscode`
   with `--no-git.push --no-git.requireUpstream --no-git.requireCommits` (each package's checks and tests run;
   `DOCKSIDE_RELEASE_ALL` turns off `release-commits.mjs`, so a package without changes is still released). The
   commits carry the pusher's name and email.
2. **Push** the commits to the branch and the four tags; `main` and `feature/vscodeimplem` are fast-forwarded to
   the release when they can be, else the run's summary says to rebase them.
3. **Build**, `.github/scripts/release-run.sh build`: starts `vscode.yml` at the `dockside-vscode` tag and
   `plugin.yml` at the `dockside-plugin` tag (`workflow_dispatch`: a tag pushed with the workflow's token starts
   no workflow), which make the two GitHub releases. A run whose jobs were dropped without a failed one (macOS
   runners were short on 2026-12-11) is run again, up to five times.
4. **Publish**, only when both builds passed, `release-run.sh publish`: `github-packages.yml` at each npm
   package's tag, `vscode-marketplace.yml` (Open VSX too when the repository variable `OPEN_VSX` is `true`),
   `marketplace.yml` for the JetBrains Marketplace, then `website.yml` when `main` is the release.

Each step skips what is done (a package at the version, a tag, a release with its file, a version on npm or on the
JetBrains Marketplace; `vsce` and `ovsx` skip duplicates), so pushing the branch again or re-running the workflow
continues a release that stopped. Started by hand (Actions › Release › Run workflow, with a version) it is a dry
run: it prepares and pushes nothing. Tried on a clone on 2026-12-11: 0.4.0 → 0.5.0 gave four commits and four tags,
and a second run changed nothing.

### Publishing a release on its own

`.github/workflows/vscode-marketplace.yml`, started by `release.yml` or by hand with the release tag (`gh workflow run
vscode-marketplace.yml -f release=dockside-vscode@0.1.0`) and the registries (both, or one of them):

1. Downloads the VSIX files of the release, as built and notarized on the tag; nothing is built again. Each must be
   the tag's version, all from one publisher.
2. VS Code Marketplace: `vsce publish --oidc --skip-duplicate --packagePath <files>` (vsce 4.1.1), with Trusted
   Publishing: the job's OIDC token (`id-token: write`), no stored token. Azure DevOps retired global PATs on
   2026-12-01. The publisher `sbaiahmed1` has a policy for owner `sbaiahmed1`, repository `dockside`, workflow
   `vscode-marketplace.yml` and no environment (made 2026-12-11): renaming the file needs a new policy.
3. Open VSX: `ovsx publish --trusted-publishing --skip-duplicate --packagePath <files>` (ovsx 1.5.0): trusted
   publishing as well, the job's OIDC token exchanged for a short-lived one. The extension `sbaiahmed1.dockside-rn`
   has a trusted publisher for GitHub, `sbaiahmed1/dockside`, workflow `vscode-marketplace.yml`, no environment
   (registered 2026-12-11; Open VSX allows one per extension). The namespace `sbaiahmed1` was claimed and verified
   on 2026-12-11; 0.4.0 was published with the `OVSX_TOKEN` secret, which is no longer used.
4. Each store's link in the run's summary. A version already on a store is skipped, so a failed run can be started
   again.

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
  selection dropped on the first tree value). The plugin's `IntellijEditorsTest` failed in some runs (from run
  48700505020): the platform writes a saved document's bytes in the background (`vfs.async-content-write.enabled`),
  so the test's read could come before the write or in the middle of it. Nothing wrote the old text again.
  `IntellijEditors.edit` now returns once the file holds the saved text, which `npm install` after an upgrade and the
  translations' rescan rely on as well. The integration tests run in their own `integration` job, see
  [testing.md](testing.md).)
  - test: a failing unit test in any of `core`, `daemon`, `plugin`, `vscode`, `runtime-js`, `packages/mcp`
    fails the job.
- [ ] **CI package job** with the VSIX checks and the `vscode-latest` pre-release. Done: the `package` job builds
  the darwin-arm64 VSIX with `npm run package`, signed with the Developer ID from the repository secrets (a
  keychain of the run only), and uploads it; green on every run so far. On `main` and on runs started by hand it
  is notarized too, with an App Store Connect API key from the secrets ([daemon-packaging.md](daemon-packaging.md)):
  run 48766415809, accepted in 86 seconds. Missing: the `vscode-latest` pre-release, which a run started by hand
  on `main`, or a release, makes.
  - test: the VSIX from the pre-release installs with "Install from VSIX…" and starts on a clean Mac.
- [x] **release-it for `vscode/`** and the tag workflow (done: `vscode/.release-it.json`, `release` and
  `release:dry` scripts, `scripts/release-commits.mjs`, the release step of `vscode.yml` on `dockside-vscode@*`
  tags, the store icon. `npm run release:dry` on 2026-12-11: 0.0.1 → 0.1.0, 198 commits, the changelog with the
  `core` and `daemon` features. No version released yet.)
  - test: `npm run release:dry` in `vscode/` lists the expected commits and next version.
- [x] **Marketplace and Open VSX publishing** (done: `vscode-marketplace.yml`, trusted publishing on both stores,
  the verified `sbaiahmed1` namespace, `OPEN_VSX=true`; 0.4.0 on the VS Code Marketplace and Open VSX on
  2026-12-11).
- [ ] **Release from a `release/<version>` branch** (done: `release.yml`, `release-prepare.sh`, `release-run.sh`,
  the dry run on a clone; missing: a first release through it).
  - test: push `release/<next version>`; the four packages are released and published at that version.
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
- The first changelog lists every commit since the start (198): trim it by hand before the first release if wanted.
- The publisher is the author's own, `sbaiahmed1` (a Marketplace publisher can hold other extensions), and the
  extension name is `dockside-rn`: the extension id is `sbaiahmed1.dockside-rn`, fixed once released. The Open
  VSX namespace must be `sbaiahmed1` as well.
- The Marketplace wants extension names unique across all publishers, not only within one: `dockside` belongs
  to `JonEllwood.dockside`, and both `vsce publish` and an upload by hand were refused with "The extension
  'dockside' already exists in the Marketplace". Hence `dockside-rn`, shown as "Dockside for React Native".
- macOS runners and notarization add minutes to every build: CI notarizes on `main` and on runs started by hand,
  not on other pushes or pull requests; release tags are notarized too.
