# <Feature name>

<!--
Copy this file for each feature. Keep the eight headings in this order, with the same wording, so a grep can
check every file. A checkbox is ticked only once the item works in VS Code and has been checked on the iOS
simulator and the Android emulator (or on the one platform that can do it, with the reason noted), the same
rule as docs/plugin-roadmap.md.
-->

**Phase:** P0 | P1 | P2 | P3 | P4 · **Status:** not started | in progress | done

## Goal

One paragraph: what the user gets in VS Code, and how it compares with the JetBrains plugin.

## JetBrains reference

Where the feature lives today. Paths are relative to the repository root.

- Kotlin: `plugin/src/main/kotlin/dev/dockside/<package>/<File>.kt`
- UI: `plugin/src/main/kotlin/dev/dockside/ui/<Panel>.kt` (names its actions)
- runtime-js: `runtime-js/src/<module>.ts` (names the runtime handlers it calls)
- Helpers or resources: `sim-helper/...`, `android-helper/...`, `plugin/src/main/resources/...`

## Core work

What moves into the `core` Gradle module (see `foundations/core-extraction.md`), which IntelliJ API is
replaced and by what, and what the daemon exposes (see `foundations/daemon-protocol.md`).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `<domain>.<verb>` | request | `{ … }` → `{ … }` |
| `<domain>/<event>` | event | `{ … }` |

## VS Code surface

- Views and webview panels (see `foundations/webview-ui.md`)
- Commands (`dockside.<verb>`), menus, keybindings, status bar items
- Editor APIs (CodeLens, Diagnostics, CodeActions, `WorkspaceEdit`, debug API …), see
  `foundations/editor-integration.md`

## Sub-features

One checkbox per internal capability, each broken into steps in this order: core → protocol → extension
UI → test.

- [ ] **<Sub-feature>**: what it does.
  - core: …
  - protocol: …
  - extension: …
  - test: …

## Depends on

Links to the foundation docs and to other features that have to exist first.

## Acceptance

Steps to check parity by hand on `examples/expo-app`, on the iOS simulator and the Android emulator.

## Gaps, risks, open questions

What VS Code cannot do the same way, what is not verified yet, and decisions still to take.
