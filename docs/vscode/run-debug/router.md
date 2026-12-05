# Router

**Phase:** P2 · **Status:** not started

## Goal

Above the device screen in VS Code, a URL bar shows the app's current route (an Expo Router path such as
`/explore`, or React Navigation route names joined by `›`), lists the known routes, and opens a route typed or picked
there: inside the app with Expo Router (no iOS deep-link confirmation), by deep link for full URLs, or by navigating
to route names. Back and Home buttons sit next to it. `RouterService` and its Expo Router file scan come from `core`;
the runtime side (`runtime-js/src/router.ts`) is unchanged.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/router/RouterService.kt` (`CurrentRoute { display, names, canGoBack }`;
  `routes` from Expo Router files or navigator route names; listens to runtime `route` messages; `refresh` calls
  `routerState`; `open(target)`: a URL with `://` → `DeviceSettingsService.openUrl`, Expo Router path →
  `routerOpenPath`, else the scheme link `<scheme>://path`, else `routerNavigate { names }`; waits up to 10 s for a
  launched app to connect; `back()` → `routerBack`; Expo Router routes rescanned on VFS create, delete, move and
  rename events under the routes folder; `ExpoRoutes.appDirectory`, `scan`, `pathFromFile`, `pathFromRouteNames`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/DevicePanel.kt` (`createUrlBar`: editable combo "Current route. Type a
  path (e.g. /explore) or a deep link and press Enter.", *Navigate back*, *Go to the first route*).
- runtime-js: `runtime-js/src/router.ts` (handlers `routerState`, `routerBack`, `routerNavigate`, `routerOpenPath`,
  `routerDetach`; `route` messages on navigation state changes).
- Related: `plugin/src/main/kotlin/dev/dockside/settings/PushService.kt` (`scheme()` from app.json),
  `plugin/src/main/kotlin/dev/dockside/settings/DeviceSettingsService.kt` (`openUrl`).
- Tests today: `plugin/src/test/kotlin/dev/dockside/router/ExpoRoutesTest.kt`, `runtime-js/test/router.test.ts`.

## Core work

- `RouterService` loses `@Service`. The VFS listener (`VirtualFileManager.VFS_CHANGES`) is replaced: the extension
  watches `<appRoot>/app/**` or `<appRoot>/src/app/**` (whichever `ExpoRoutes.appDirectory` returns) with
  `createFileSystemWatcher` and calls `router.refreshRoutes`.
- `open` failures notify through `ui/notify` instead of `NotificationGroupManager`.
- Timeline notes (`TimelineService.note`) stay in core.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `router.state` | request | `{}` → `{ current: CurrentRoute \| null, routes: string[], routesDir: string \| null }` |
| `router.open` | request | `{ target: string }` → `{}` (errors reported as `ui/notify`) |
| `router.back` | request | `{}` → `{}` |
| `router.refreshRoutes` | request | `{}` → `{ routes: string[] }` |
| `router/changed` | event | `{ current: CurrentRoute \| null, routes: string[] }` |

## VS Code surface

- In the device webview ([device.md](device.md)): a URL bar row with Back, Home and an input with a datalist of
  `routes`; Enter calls `router.open`. The input is not overwritten while it has focus, as today.
- Command `dockside.openRoute`: QuickPick of the routes, with free text accepted (a path or a deep link).
- Command `dockside.navigateBack`.

## Sub-features

- [ ] **Current route**: shown as an Expo Router path or as route names; Back enabled when `canGoBack`.
  - core: `RouterService.update` unchanged.
  - protocol: `router.state`, `router/changed`.
  - extension: URL bar text and Back state.
  - test: `runtime-js/test/router.test.ts`; contract test from a fake `route` message to `router/changed`.
- [ ] **Route list**: Expo Router paths from files (before the app runs, refreshed on file changes) or navigator
  route names from the app.
  - core: `ExpoRoutes.scan` unchanged.
  - protocol: `router.refreshRoutes`, `router/changed`.
  - extension: file watcher, datalist, QuickPick.
  - test: `ExpoRoutesTest`; e2e: add `examples/expo-app/src/app/tmp-route.tsx`, the list gains `/tmp-route`.
- [ ] **Navigate by path (Expo Router in-app)**: `routerOpenPath` navigates as a `<Link>` would.
  - core: `open` unchanged.
  - protocol: `router.open`.
  - extension: Enter in the URL bar, QuickPick pick.
  - test: manual.
- [ ] **Deep links**: a target with `://` opens with `simctl openurl` / `adb am start -d`; a path without Expo Router
  in-app support falls back to `<scheme>://path`.
  - core: through `DeviceSettingsService.openUrl` (see [device-settings.md](device-settings.md)).
  - protocol: `router.open`.
  - extension: none.
  - test: manual with `expoapp://explore`.
- [ ] **Navigate by route names (React Navigation)**: `A › B` or `A/B` → nested `navigate`.
  - core: unchanged.
  - protocol: `router.open`.
  - extension: none.
  - test: `runtime-js/test/router.test.ts`.
- [ ] **Back and Home**: `routerBack`; Home opens the first route (or `/`).
  - core: `back()`.
  - protocol: `router.back`, `router.open`.
  - extension: buttons and `dockside.navigateBack`.
  - test: manual.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md).
- [device.md](device.md) (the URL bar lives in the device view), [run.md](run.md),
  [device-settings.md](device-settings.md) (`openUrl`).

## Acceptance

On `examples/expo-app` (Expo Router, scheme `expoapp`), iOS simulator then Android emulator:

1. Before running, the URL bar's list has `/`, `/explore`, `/shop`, `/shop/cart`, `/dev-lab`, `/a11y-lab`, `/tour` …
   (from `examples/expo-app/src/app/`).
2. Run App: the bar shows `/`. Tap the Explore tab on the device: it shows `/explore`.
3. Type `/shop/cart`, Enter: the app opens the cart without an iOS "Open in…?" prompt. Back returns; Home goes to the
   first route.
4. Type `expoapp://explore`, Enter: the deep link opens it (iOS asks for confirmation the first time).
5. Create `examples/expo-app/src/app/tmp-route.tsx`: `/tmp-route` appears in the list; delete it: it goes.

## Gaps, risks, open questions

- The exact list in step 1 depends on how `ExpoRoutes.scan` treats layouts, groups and dynamic segments
  (`[id].tsx`); write the expected list from `ExpoRoutesTest` when implementing.
- Datalist UX inside a webview is basic; a custom dropdown from the webview kit may be needed.
