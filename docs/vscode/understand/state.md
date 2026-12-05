# State

**Phase:** P3 · **Status:** not started

## Goal

In VS Code, a State view finds the app's Redux, Zustand, Jotai and React Query stores among its module exports and
providers, and lays them out like Redux DevTools: the store in a picker, the action log (newest first, with how
many values each action changed, thunks and no-change actions greyed, a filter), and for the selected action three
tabs: **Diff** (paths, old → new; double-click shows the path in the state), **Action** (its payload) and
**State** (the state after it), each a foldable JSON tree in the editor's colours, with folds kept from one action
to the next. **Jump to This State** time-travels Zustand, Jotai and Redux stores; **Refetch Query** and
**Invalidate Query** act on React Query. **Follow the App** refreshes every two seconds while the view is
visible. Same as the JetBrains State tab (`docs/plugin-roadmap.md` §2, State inspector).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/state/StateService.kt` (`Change` with `pathText`, `Entry` (`seq`,
  `time`, `label`, `thunk`, `payload`, `changes`, `changeCount`), `Source` (`id`, `kind`, `name`, `canJump`,
  `state`, `history`); `list()` (runtime `stateList`, 20 s), `stateAt(source, entry)` (`stateAt`),
  `jump(source, entry)` (`stateJump`), `query(source, action, key)` (`stateQuery`)).
- runtime-js: `runtime-js/src/state.ts` (store discovery `isZustand`, `isRedux`, `isQueryClient`, Jotai store,
  the Redux DevTools hook `__REDUX_DEVTOOLS_EXTENSION__` that makes Redux stores jumpable after a reload, diffs
  recorded identity-first, full state only for the selected action, always valid JSON with cycles, functions and
  long lists cut as `{"__dockside": text}`; handlers `stateList`, `stateAt`, `stateJump`, `stateQuery`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/StatePanel.kt`: toolbar with **Refresh**, **Follow the App**
  (toggle), **Jump to This State** (also the action log's context menu `DocksideStateHistory`), **Refetch Query**,
  **Invalidate Query** (both ask for a query key as JSON, e.g. `["profile"]`), **Expand All**, **Collapse All**;
  store picker; "Filter actions" field; `EntryRenderer` (`ƒ` for thunks, type prefix greyed, "N changes", time);
  `ChangeRenderer` (path, `before → after`, added / removed); tabs **Diff**, **Action**, **State**; `JUMP_HELP`
  text for Redux stores that cannot jump yet; `follow()` (every 2 s while shown).
- JSON tree: `plugin/src/main/kotlin/dev/dockside/ui/JsonTree.kt` (**Copy Value**, **Copy Path**, expand / collapse,
  `show(json, keepFolds)`, `reveal(path)`, `summary`, `pretty`, `isSpecial` / `specialText`, `decodeNested`).
- MCP: `rn_state`, `rn_state_jump` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `runtime-js/test/state.test.ts`, `plugin/src/test/kotlin/dev/dockside/ui/JsonTreeTest.kt`.

## Core work

- Move `state/StateService.kt` into `core`: replace `@Service` + `Project` with `DocksideContext`; nothing else is
  IntelliJ-bound. The runtime half (`runtime-js/src/state.ts`) is reused as it is.
- The JSON tree's pure helpers (`summary`, `pretty`, `pathText`, special values, `decodeNested`) are re-written in
  TypeScript in the webview kit (`foundations/webview-ui.md`); keep both implementations on one shared fixture set
  so they show the same text.
- `Source.state` and `stateAt` return JSON text; the protocol passes it as a string, parsed in the webview (avoids
  re-encoding large states twice).

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `state.list` | request | `{}` → `{ sources: StateSource[] } \| null` (null: app not connected) |
| `state.stateAt` | request | `{ id: string, seq: number }` → `{ json: string \| null }` |
| `state.jump` | request | `{ id: string, seq: number }` → `{ ok: boolean }` |
| `state.query` | request | `{ id: string, action: "refetch" \| "invalidate", key: string }` → `{ ok: boolean }` |

`StateSource` = `{ id, kind: "redux" | "zustand" | "jotai" | "react-query", name, canJump: boolean, state: string,
history: { seq, time, label, thunk, payload?: unknown, changes: { path: (string | number)[], pathText: string,
kind: "added" | "removed" | "changed", before?: unknown, after?: unknown }[], changeCount }[] }`.

No event: the view polls `state.list` every 2 s while **Follow the App** is on and the view is visible, as today.

## VS Code surface

- A **State** webview view in the `dockside` container: store picker (`<select>`, "name (Kind)"), filter box,
  action log (virtualized), and the Diff / Action / State tabs with the webview kit's JSON tree.
- Commands (view title): `dockside.refreshState`, `dockside.followState` (toggle; context key
  `dockside.stateFollowing`), `dockside.jumpToState`, `dockside.refetchQuery`, `dockside.invalidateQuery`,
  `dockside.stateExpandAll`, `dockside.stateCollapseAll`. **Jump to This State** is also in the log's context
  menu (webview context menus through `webview/context` and `data-vscode-context`, see open questions).
- Query key input: `vscode.window.showInputBox({ prompt: "Query key (JSON, e.g. [\"profile\"])" })` in place of
  `Messages.showInputDialog`.
- JSON tree context menu: **Copy Value**, **Copy Path** → `vscode.env.clipboard.writeText`.
- Visibility: `WebviewView.onDidChangeVisibility` stops polling when hidden (replaces `isShowing`).
- No settings.

## Sub-features

- [ ] **Find the stores**: Zustand, Redux, Jotai atoms and React Query clients among module exports and providers.
  - core: `StateService.list()`.
  - protocol: `state.list`.
  - extension: **Refresh**; empty text "Refresh to find Redux, Zustand, Jotai and React Query state"; "The app is
    not connected." when null.
  - test: `runtime-js/test/state.test.ts`; protocol contract test with a fake bridge.
- [ ] **Action log**: newest first, thunks marked `ƒ` and greyed, no-change actions greyed, "N changes" and time,
      type prefix (`counter/`) lighter; filter by text.
  - extension: list renderer ported from `EntryRenderer`; filter in the webview.
  - test: webview unit test on a recorded `StateSource`.
- [ ] **Diff tab**: path, old → new (added / removed marked), one-line summaries of objects; double-click reveals
      the path in the State tab; "A thunk changes nothing itself: the actions it dispatches do".
  - extension: list with `--vscode-gitDecoration-deletedResourceForeground` / `addedResourceForeground` colours;
    `reveal(path)` in the tree.
  - test: webview unit test of the summaries against the Kotlin `JsonTree.summary` fixtures.
- [ ] **Action tab**: the payload as a JSON tree; "This action carries nothing besides its type".
  - extension: JSON tree.
- [ ] **State tab**: the state after the selected action (fetched with `stateAt`), folds kept while the same store
      stays selected; JSON kept inside strings decoded and marked "JSON string"; special values
      (`{"__dockside": …}`) shown as text.
  - core: `stateAt`.
  - protocol: `state.stateAt`.
  - extension: JSON tree with `keepFolds`; **Expand All** / **Collapse All**; **Copy Value** / **Copy Path**.
  - test: `JsonTreeTest.kt` cases replayed against the TypeScript tree.
- [ ] **Time travel**: **Jump to This State** for Zustand, Jotai and Redux; for a Redux store made before Dockside
      connected, the JUMP_HELP text ("reload JavaScript…").
  - core: `jump`.
  - protocol: `state.jump`.
  - extension: command and context menu; message when `canJump` is false.
  - test: by hand (below); runtime test of `jump`.
- [ ] **React Query: Refetch / Invalidate** a query by key.
  - core: `query`.
  - protocol: `state.query`.
  - extension: input box, then refresh.
  - test: runtime test of `query`.
- [ ] **Follow the App**: refresh every 2 s while on and visible.
  - extension: timer in the extension host gated on `onDidChangeVisibility`.
  - test: `@vscode/test-electron` test that no `state.list` is sent while the view is hidden.
- [ ] **MCP tools `rn_state` and `rn_state_jump`** keep working when VS Code hosts the daemon.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (`runtime` first),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [../foundations/webview-ui.md](../foundations/webview-ui.md)
  (JSON tree, virtualized list, tabs), [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (connected app). Used by [timeline.md](timeline.md) (State lane).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator, with the StateLab preview
(`src/app/dev-lab.tsx`, stores in `src/lab/state.ts`) and the shop (Redux):

1. **Refresh**: the picker lists the Zustand cart store, the Redux store, the Jotai theme atom and the React Query
   client.
2. Tap StateLab's buttons with **Follow the App** on: actions appear within 2 s with their change counts.
3. Select a Redux action: Diff shows `counter.value 1 → 2`; double-click shows it in State; folds stay when another
   action is selected.
4. **Jump to This State** on an earlier Zustand entry: the screen shows the old count. For Redux, reload JS first
   if the help text says so.
5. **Refetch Query** with its key: a refetch shows in the log.
6. Add a product to the cart in the shop: the redux-persist value shows "JSON string" decoded in the tree.

## Gaps, risks, open questions

- Webview context menus (`webview/context` menu contribution with `data-vscode-context`) are assumed for the log's
  **Jump to This State** and the tree's **Copy Value** / **Copy Path**; not verified against the current API. A
  fallback is an in-webview menu.
- Polling every 2 s re-sends all histories. If that is too heavy on big apps, add a `state/changed` event fed by the
  runtime (not in JetBrains today).
- Two JSON tree implementations (Kotlin Swing and TypeScript) must stay in step; the shared fixtures are the guard.
