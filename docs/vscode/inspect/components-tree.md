# Components tree

**Phase:** P2 · **Status:** done

## Goal

A Components view in the Dockside container shows the running app's React component tree, kept live while the
view is visible, with search, a "Show Host Views" toggle and expand/collapse all. Selecting a component outlines
it on the device for four seconds and shows its details: key, props, hooks with their state, class state, the
"Rendered by" owner chain, and links to where it is defined and where it is used. Values can be edited in place
and the app re-renders. Picking on the device or following the editor cursor reveals the component in the tree.
Same features as the JetBrains Components tab.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/components/ComponentTreeService.kt` (`ComponentNode`,
  `ComponentTree` with `truncated`, `ValueItem`, `HookItem`, `Owner`, `ComponentDetails`, `EditTarget`
  (Prop, Hook(index), ClassState); `setWatching(owner, on)` with `watchTree`/`treeChanged`, `refresh`, `details`,
  `edit`, `highlight` (4 s), `showRect`, `clearHighlight`, `open(details, usage)`, `reveal`, `parseTree`)
- UI: `plugin/src/main/kotlin/dev/dockside/ui/ComponentsPanel.kt` (actions Refresh, Show Host Views, Expand All,
  Collapse All; search field; auto-expand of single-child wrappers; expanded state kept across refreshes;
  details sections Props / Hooks / State, "Rendered by" links, "Defined in" and "Used in" links; inline value
  editor popup (JSON, or plain text for strings) with a notification when the app refuses the edit),
  `plugin/src/main/kotlin/dev/dockside/ui/JsonTree.kt` (value tree)
- runtime-js: `runtime-js/src/tree.ts` (`componentTree`, `componentDetails`, `componentFrame`, `editProp`,
  `editHookState`, `editClassState`, `watchTree` and the throttled `treeChanged` message from
  `onCommitFiberRoot`, `describeValue`, `describeHooks`, `definitionSite`), `runtime-js/src/fiber.ts`
- MCP: `rn_component_tree`, `rn_component_details`, `rn_component_edit` in
  `plugin/src/main/kotlin/dev/dockside/mcp/DebugTools.kt`
- Tests: `plugin/src/test/kotlin/dev/dockside/components/ComponentParsingTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/components/ComponentsIntegrationTest.kt`, `runtime-js/test/tree.test.ts`

## Core work

`ComponentTreeService` moves to `core` unchanged apart from `@Service`/`thisLogger`/`Project` → `DocksideContext`.
Watching is reference-counted per owner; in the daemon each subscribed webview is an owner (`components.watch`
with a client-chosen owner id). Locations (`definition` and usage) are resolved through `InspectorService.location`
in `core`; `open()` becomes "return the location" and the extension navigates.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `components.watch` | request | `{ owner: string, on: boolean }` → `{ watching: boolean }` |
| `components.setIncludeHost` | request | `{ on: boolean }` → `{}` (triggers a refresh) |
| `components.refresh` | request | `{}` → `{}` |
| `components.details` | request | `{ id: number }` → `{ id, name, key?, host, props: ValueItem[], hooks: [{ index, kind, value: ValueItem }], state?: ValueItem[], owners: [{ id, name }], location?: Frame, usage?: Frame } \| null` |
| `components.edit` | request | `{ id, target: "prop" \| "classState" \| { hook: number }, path: (string\|number)[], value: Json }` → `{ applied: boolean }` |
| `components.highlight` | request | `{ id: number }` → `{}` (rect shown 4 s through `components/highlight`) |
| `components.reveal` | request | `{ id: number }` → `{}` |
| `components/tree` | event | `{ roots: ComponentNode[], truncated: boolean } \| null` (null when the runtime disconnects) |
| `components/highlight` | event | `{ rect: NormalizedRect \| null }` |
| `components/reveal` | event | `{ id: number }` |

`ComponentNode` is `{ id, name, key?, host, children: ComponentNode[] }`; `ValueItem` is the recursive value
description from `describeValue` (`name`, `kind`, `preview`, `path`, `editable`, `children?`; `path`
addresses the value for `components.edit`); `Frame` is
`{ file, line, column }`. TS types are generated as described in
[daemon-protocol.md](../foundations/daemon-protocol.md).

## VS Code surface

- Webview view `dockside.components` in the `dockside` container (a native `TreeView` cannot show the details
  pane or edit values inline; see [webview-ui.md](../foundations/webview-ui.md)): split tree / details, virtualized
  tree, search box, toolbar.
- Commands: `dockside.components.refresh`, `dockside.components.toggleHost`, `dockside.components.expandAll`,
  `dockside.components.collapseAll`, `dockside.components.openDefinition`, `dockside.components.openUsage`
  (also as view title actions).
- Visibility: `WebviewView.onDidChangeVisibility` drives `components.watch` (replaces the Swing
  `HierarchyListener` on `SHOWING_CHANGED`).
- Editor APIs: `window.showTextDocument` for "Defined in" / "Used in"; `window.showWarningMessage` when an edit is
  refused.

## Sub-features

- [x] **Live tree**: the tree follows commits while a view shows it.
  - done: `components.watch` per owner (`panel` for the webview, cleared when the panel is disposed); `components.getTree` for the first read; `components/tree` sent only when the tree changes; the first tree opens along the single-child chain.
  - core: `setWatching(owner, on)`, `watchTree` call, `treeChanged` → `refresh`, tree cleared on disconnect.
  - protocol: `components.watch`, `components/tree`.
  - extension: visibility → watch; keep expanded ids and selection across updates; auto-expand chains of
    single-child wrappers to the first branch (as `ComponentsPanel`); "Run the app to see its components." when
    null; a "truncated" notice.
  - test: `ComponentParsingTest` stays; contract test with a fake runtime that sends `treeChanged` and expects a
    new `components/tree`; webview unit test that expansion survives an update.
- [x] **Show Host Views**: include `View`, `Text` and other host components.
  - done: toolbar toggle, kept in the webview page state; host nodes carry their native names (`RCTView`, `RNSScreen`, …).
  - core: `includeHost` → `componentTree { host }`.
  - protocol: `components.setIncludeHost`.
  - extension: toggle action, state kept in workspace state.
  - test: contract test comparing node counts with and without hosts on a fixture.
- [x] **Search**: filter by name or key, matches keep their ancestors, everything expanded while filtering.
  - done: `filterTree` in `webview/components/tree.ts`; the list scrolls to the first match, also horizontally.
  - core: none (client side, as in Swing).
  - protocol: none.
  - extension: search field in the webview.
  - test: webview unit test on a recorded tree.
- [x] **Expand All / Collapse All / Refresh**.
  - done: buttons in the webview toolbar.
  - core: `refresh`.
  - protocol: `components.refresh`.
  - extension: view title actions.
  - test: webview unit test.
- [x] **Select → outline on device**: selection highlights the component for 4 s and selects it for Styles.
  - done: `components.select` highlights (through `inspector/highlight`) and selects for Styles.
  - core: `highlight` via `componentFrame`; `StyleService.select(id)`.
  - protocol: `components.highlight`, `components/highlight`; `style.select` ([styles.md](styles.md)).
  - extension: device view draws `components/highlight`.
  - test: e2e on both platforms: select a button, assert an outline event with a non-empty rect.
- [x] **Details: props, hooks, state**: grouped sections, foldable values (JSON tree).
  - done: foldable Props / Hooks / State sections.
  - core: `details(id)`.
  - protocol: `components.details`.
  - extension: JSON tree component from the webview kit, one section per group, hook kind shown (`State`,
    `Reducer`, `Memo`, `Ref`, …).
  - test: webview snapshot test from `ComponentsIntegrationTest` payloads.
- [x] **Edit a value**: props, hook state, class state; JSON, or plain text for strings.
  - done: double-click or Enter on an editable leaf; `parseInput` ported from Kotlin; refused edits show a warning.
  - core: `edit` (→ `editProp` / `editHookState` / `editClassState`, refresh when applied).
  - protocol: `components.edit`.
  - extension: inline editor in the details pane; invalid JSON is rejected before sending; not applied →
    warning message.
  - test: e2e on `src/app/dev-lab.tsx`: change a counter's hook state, assert the device text changes.
- [x] **Rendered by**: owner chain links; clicking selects the owner (revealing it if filtered or collapsed).
  - done: up to six owner links; clicking clears a search that hides the owner, then selects it.
  - core: `owners` in details; `reveal`.
  - protocol: `components.reveal`, `components/reveal`.
  - extension: link row; reveal expands ancestors and scrolls.
  - test: webview unit test.
- [x] **Defined in / Used in**: open the component's definition and the JSX that created it.
  - done: links call `components.open`; the daemon opens the location.
  - core: `location` (definition site) and `usage` resolved in `details`.
  - protocol: in `components.details`.
  - extension: `showTextDocument`; the follow-cursor ignore window is set first (see
    [element-inspector.md](element-inspector.md)).
  - test: e2e: "Defined in" of a screen opens its file under `examples/expo-app/src/app/`.
- [x] **Reveal from device or editor**: Inspect picks and Follow Editor Cursor select the node.
  - done: `components/reveal` selects and scrolls without highlighting again.
  - core: `reveal` called by `ElementLocator` and the device pick.
  - protocol: `components/reveal`.
  - extension: select + scroll into view without re-sending `components.highlight` (no echo loop).
  - test: e2e with Inspect on.

## Settled during the work

- Components is a tab of the Dockside panel webview (Inspect → Components), not a separate `dockside.components`
  view, like the other tools. Its toolbar lives in the webview, so there are no view-title commands.
- `components.select` (highlight + Styles selection) replaces `components.highlight`; the outline travels on the
  existing `inspector/highlight` event, so there is no `components/highlight`.
- `components.open { id, usage }` replaces returning locations: the daemon navigates, as in the inspector.
- `components.edit` takes `kind` (`prop` / `hook` / `classState`) plus `index` instead of a `target` union.
- `components.getTree` was added: the tree is a StateFlow, so an unchanged tree is never sent again and a client
  that joins late must ask for it.
- The panel's dispose sends `components.watch { owner: "panel", on: false }`.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`components/`, `inspector/`, `runtime/`)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md)
- [foundations/webview-ui.md](../foundations/webview-ui.md) (virtualized tree, JSON tree, inline editor)
- [foundations/extension-shell.md](../foundations/extension-shell.md) (Dockside panel, tab visibility)
- [run-debug/device.md](../run-debug/device.md) (highlight overlay), [run-debug/run.md](../run-debug/run.md)
- [element-inspector.md](element-inspector.md), [styles.md](styles.md)

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. Open the Components view with the app running: the tree appears and changes when you navigate to Explore.
2. Turn on Show Host Views: `View` and `Text` nodes appear.
3. Search "tab": only matching nodes and their ancestors remain.
4. Select a component: it is outlined on the device for about 4 seconds; props and hooks are listed.
5. On the dev lab screen, edit a `useState` value: the device updates.
6. "Defined in" and "Used in" open the right lines.
7. Hide the view: the daemon stops watching (no `components/tree` events in the trace).

## Acceptance results

- Integration check "shows the component tree live while watched, with details, edits and the code behind":
  - iOS (iPhone 17): 812 components, 1118 with host views; outline shown; `HomeScreen(./index.tsx)` found;
    explore.tsx opened; tick hook set to 5000 and SlowList showed 5000; no tree events once unwatched.
  - Android (Medium_Phone_API_37.0): 1041 components, 1512 with host views; same results.
- By hand (iOS): the tab opens on the first branch; searching "HomeScreen" scrolls to the deep match; selecting it
  shows "Defined in index.tsx:35", the owner chain, props and hooks, and outlines the screen on the device.

## Gaps, risks, open questions

- Large trees (thousands of nodes) over JSON-RPC on every commit: the runtime already throttles `treeChanged`;
  the daemon should send the tree only when it changed (hash) and the webview must virtualize. A diff format
  can wait until measured.
- A native `TreeView` would match VS Code's look and accessibility better but cannot host the details pane;
  decision recorded in webview-ui.md.
- Several VS Code windows on one project each have their own daemon and runtime connection: whether two daemons
  can attach to one app is covered in [run-debug/run.md](../run-debug/run.md).
