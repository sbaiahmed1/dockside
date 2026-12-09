# Router

**Phase:** P2 · **Status:** done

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

- [x] **Current route** (done: `router.state`, `router/changed`; also read again after a JS reload, see the progress notes): shown as an Expo Router path or as route names; Back enabled when `canGoBack`.
  - core: `RouterService.update` unchanged.
  - protocol: `router.state`, `router/changed`.
  - extension: URL bar text and Back state.
  - test: `runtime-js/test/router.test.ts`; contract test from a fake `route` message to `router/changed`.
- [x] **Route list** (done: the extension watches `src/app` and `app` under the app root and calls `router.refreshRoutes`): Expo Router paths from files (before the app runs, refreshed on file changes) or navigator
  route names from the app.
  - core: `ExpoRoutes.scan` unchanged.
  - protocol: `router.refreshRoutes`, `router/changed`.
  - extension: file watcher, datalist, QuickPick.
  - test: `ExpoRoutesTest`; e2e: add `examples/expo-app/src/app/tmp-route.tsx`, the list gains `/tmp-route`.
- [x] **Navigate by path (Expo Router in-app)** (done: waits up to 5 s for the app's navigation after a reload): `routerOpenPath` navigates as a `<Link>` would.
  - core: `open` unchanged.
  - protocol: `router.open`.
  - extension: Enter in the URL bar, QuickPick pick.
  - test: manual.
- [x] **Deep links** (done: checked on Android; on iOS the system asks first, so by hand only): a target with `://` opens with `simctl openurl` / `adb am start -d`; a path without Expo Router
  in-app support falls back to `<scheme>://path`.
  - core: through `DeviceSettingsService.openUrl` (see [device-settings.md](device-settings.md)).
  - protocol: `router.open`.
  - extension: none.
  - test: manual with `expoapp://explore`.
- [x] **Navigate by route names (React Navigation)** (done: no change in core or the runtime): `A › B` or `A/B` → nested `navigate`.
  - core: unchanged.
  - protocol: `router.open`.
  - extension: none.
  - test: `runtime-js/test/router.test.ts`.
- [x] **Back and Home** (done: URL bar buttons and `dockside.navigateBack`; `dockside.openRoute` takes an optional target): `routerBack`; Home opens the first route (or `/`).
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
- Settled: the list in acceptance 1 is what `ExpoRoutes.scan` gives for `examples/expo-app/src/app/`: `/`,
  `/a11y-lab`, `/dev-lab`, `/explore`, `/shop`, `/shop/[id]`, `/shop/cart`, `/shop/crash`, `/shop/order/[id]`,
  `/shop/orders`, `/shop/slow`, `/tour` (layouts left out, dynamic segments as written).
- Settled: `router.open` errors are not answered to the request; core's `open` reports them as a notice ("Could not
  open …"), so the request answers at once. A blank target is refused (INVALID_PARAMS).
- Settled: the extension watches the routes folders itself (the daemon has no file watcher): both `src/app` and `app`
  under the app root, whatever `router.state` says, so the watch does not depend on the first answer.
- Settled: the URL bar is an `<input>` with a `<datalist>`; good enough so far. It is hidden when the app has neither
  routes nor a current route.

## Progress notes

Done on `feature/vscode-router`:

- runtime-js: just after a JS reload Expo Router's `router.navigate` did nothing, because the root layout was not
  mounted yet, and `routerOpenPath` still answered "handled". It now waits (up to 5 s) for the navigation container to
  be ready. Unit test in `runtime-js/test/router.test.ts`.
- core: a reload keeps the CDP connection, so `RouterService` never read the route again and the new JS never got its
  route listener. On the runtime's "ready" it now asks `routerState` until the navigation is mounted (up to 10 s).
  `routesDirectory()` and `refreshRoutes()` are public for the daemon. The JetBrains plugin gets both fixes.
- daemon: `RouterDomain` (`router.state`, `router.open`, `router.back`, `router.refreshRoutes`, event
  `router/changed`). `DaemonTest` covers the routes of an Expo Router fixture, a file added, and a blank target.
- extension: `webview/router/RouteBar.tsx` in the device view, `src/router/RouterControl.ts` (commands, folder watch),
  `src/router/routes.ts` (unit tested).
- Integration checks: the routes from the files and a route file added then removed (no device); on a device, the
  current route, opening `/shop` and `/shop/cart`, Back, opening `explore` by name, `expoapp://tour` on Android,
  and Home.
- Acceptance, 2026-12-09: the suite passed 16/16 on the iPhone 17 simulator and on the Android emulator, API 37,
  with the router check run right after the network check's reload. Not yet checked by hand: the iOS deep-link
  prompt (acceptance 4), and the bar's look, which moves with the panel to the side bar (next change).
