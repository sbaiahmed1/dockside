# Storage

**Phase:** P3 · **Status:** not started

## Goal

In VS Code, a Storage view reads the app's Async Storage, MMKV (the default store and the others, found from their
files), SecureStore (which cannot list its keys: the keys the app used, or one looked up by name) and expo-sqlite
databases through the app's own modules. Key-value stores show as a Key / Value / Type table with the selected value
as a JSON tree (JSON kept inside strings decoded, a Raw view, copy); values can be added, edited in a JSON-aware
editor that checks the JSON and saves it back compact when it was stored compact, and deleted. SQLite shows the
database's tables (a click shows the first 100 rows), a SQL box, NULL greyed and numbers aligned right, and the
selected row as fields with JSON cells unfolding. Same as the JetBrains Storage tab (`docs/plugin-roadmap.md` §2,
Storage inspector).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/storage/StorageService.kt` (`Store` (`kind` asyncStorage / mmkv /
  secureStore, `id`, `label`, `entries`), `Entry`, `Contents`, `QueryResult`; `list()` (runtime `storageList`, then
  again with the MMKV ids found on the device), `deviceFiles(sqliteDir)` (iOS simulator: the folder on the Mac;
  Android: `adb shell run-as <appId> ls`, debug builds), `set(store, key, value)` (`storageSet`, null removes),
  `watchSecureKey(key)` (`secureStoreKey`), `query(db, sql)` (`sqliteQuery`)).
- runtime-js: `runtime-js/src/storage.ts` (finds `@react-native-async-storage/async-storage`, `react-native-mmkv`,
  `expo-secure-store`, `expo-sqlite` among the app's modules and wraps them once to learn SecureStore keys, MMKV ids
  and database names; handlers `storageList`, `storageSet`, `sqliteQuery`, `secureStoreKey`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/StoragePanel.kt`: toolbar with **Refresh**, **Add** ("Add a key
  (SecureStore: look up a key by name)"), **Edit Value**, **Delete** (confirm "Remove key from store?"); source
  picker ("Async Storage (n)", "MMKV · id (n)", "SecureStore (keys the app used) (n)", "SQLite · name"); tables
  list (`sqlite_master`, click → `SELECT * FROM "t" LIMIT 100`); SQL field and **Run**; status ("N row(s)",
  "N row(s) changed", "SQL error: …"); details below the table only while a row is selected (title, store · type
  · size; "No value (null)", "Empty string"); `CellRenderer` (NULL greyed, numbers right); double-click a value edits
  it; Escape clears the selection.
- Value editor: `plugin/src/main/kotlin/dev/dockside/ui/ValueEditDialog.kt` (JSON pretty-printed with line numbers
  and folding, validated, saved compact when it was compact). Value view and JSON tree: `plugin/src/main/kotlin/dev/dockside/ui/JsonTree.kt`
  (`decodeNested`, **Copy Value**, **Copy Path**) and the body view shared with Network.
- MCP: `rn_storage`, `rn_sqlite` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.

## Core work

- Move `storage/StorageService.kt` into `core`: replace `@Service` + `Project` with `DocksideContext`. It already
  uses core `DeviceManager`, `Adb` and `AppRunner` state for `deviceFiles`; those must be in `core` first.
- The compact-or-pretty rule of `ValueEditDialog.value` becomes a small pure function shared by both IDEs
  (`StorageValues.save(original, edited)`), so the daemon or the extension applies the same rule.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `storage.list` | request | `{}` → `{ stores: { kind, id?: string, label, entries: { key, value: string \| null, type?: string }[] }[], databases: string[] } \| null` |
| `storage.set` | request | `{ kind, id?: string, key: string, value: string \| null }` → `{ ok: boolean }` (null removes) |
| `storage.watchSecureKey` | request | `{ key: string }` → `{}` |
| `storage.query` | request | `{ db: string, sql: string }` → `{ columns: string[], rows: (string \| null)[][], changes?: number }`; error "SQL error: …" |

No events: the view reads on **Refresh** and after each change, as today.

## VS Code surface

- A **Storage** webview view in the `dockside` container: toolbar row with the source picker, a table (virtualized,
  sortable columns optional), a tables list beside it for SQLite, the SQL box with **Run** under it, and the details
  pane (JSON tree / Raw) below while a row is selected.
- Commands (view title): `dockside.refreshStorage`, `dockside.addStorageKey`, `dockside.editStorageValue`,
  `dockside.deleteStorageKey`.
- Add: `vscode.window.showInputBox` for the key, then the value (SecureStore: key only, it is looked up).
  Delete: `vscode.window.showWarningMessage("Remove key from store?", { modal: true }, "Delete")`.
- Edit: the value opens in a real editor tab through a `FileSystemProvider` on a `dockside-storage:` scheme
  (`dockside-storage:/<kind>/<id>/<key>.json`), language JSON when the value parses, so the user gets highlighting,
  folding and validation; saving (`writeFile`) calls `storage.set` with the compact-or-pretty rule and refreshes the
  view. Invalid JSON is refused on save with "This is no longer valid JSON".
- JSON tree context menu **Copy Value**, **Copy Path** → `vscode.env.clipboard.writeText`.
- No settings.

## Sub-features

- [ ] **List the stores and databases**: Async Storage, each MMKV store (ids found from the device's `mmkv`
      folder), SecureStore keys the app used, expo-sqlite databases (from the app and the device folder).
  - core: `StorageService.list()` and `deviceFiles`.
  - protocol: `storage.list`.
  - extension: picker with counts; status "No Async Storage, MMKV, SecureStore or expo-sqlite in the app." when empty.
  - test: core test with a fake bridge and fake device listing (iOS folder and Android `run-as` output).
- [ ] **Key-value table and details**: Key / Value / Type; the same key stays selected after a refresh; the value
      as a JSON tree with JSON-in-strings decoded ("JSON string") or as Raw; title with store, type and size.
  - extension: table + details pane from the webview kit; size formatting as `NetworkPanel.formatSize`.
  - test: webview unit test on a recorded `storage.list` payload, including a redux-persist value.
- [ ] **Add, edit, delete keys** (SecureStore: look up a key by name).
  - core: `set`, `watchSecureKey`; `StorageValues.save`.
  - protocol: `storage.set`, `storage.watchSecureKey`.
  - extension: input boxes, the `dockside-storage:` editor, modal confirm; double-click a value edits it.
  - test: core unit test of the compact rule (compact stays compact, pretty stays pretty, plain text unchanged);
    `@vscode/test-electron` test that saving the virtual document sends `storage.set`.
- [ ] **SQLite browser**: tables and views from `sqlite_master` (first one opened), a click shows the first 100 rows,
      NULL greyed, numbers right, the selected row as fields with JSON cells unfolding.
  - core: `query`.
  - protocol: `storage.query`.
  - extension: tables list, table renderer, row details as fields.
  - test: protocol test against a fixture database answered by a fake bridge.
- [ ] **SQL box**: any statement; "N row(s)" for a query, "N row(s) changed" for a write, "SQL error: …".
  - extension: input + **Run** (Enter runs).
  - test: webview unit test of the status texts.
- [ ] **MCP tools `rn_storage` and `rn_sqlite`** keep working when VS Code hosts the daemon.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (`device`, `runtime`, `project` state),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [../foundations/webview-ui.md](../foundations/webview-ui.md)
  (table, JSON tree, body view shared with Network), [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (connected app; on Android a debug build for `run-as`),
  [../run-debug/network.md](../run-debug/network.md) (shared body view).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator, after a native build through Dockside
(the storage modules are native), with the StorageLab preview (`src/app/dev-lab.tsx`) and the shop (orders in
SQLite, `launches` in MMKV, `src/shop/dev-tools.ts`):

1. **Refresh**: the picker lists Async Storage, MMKV stores, SecureStore and the shop's database.
2. Select a redux-persist key in Async Storage: the tree shows the decoded slices marked "JSON string".
3. **Edit Value**: the value opens as JSON in an editor tab; change a number, save: the app reads the new value and
   the stored text is still compact.
4. **Add** a key, then **Delete** it. In SecureStore, **Add** a key the app stored: its value appears.
5. Pick the database: its tables are listed, the first one shows up to 100 rows; select a row with a JSON column:
   it unfolds. Run `UPDATE … SET …`: "1 row(s) changed".

## Gaps, risks, open questions

- The `FileSystemProvider` editor is an assumption: check that `writeFile` on save, read-only fallback for
  SecureStore when the app refuses, and closing the tab after the app reloads behave well (not verified). Simpler
  fallback: a JSON editor inside the webview (no highlighting from VS Code).
- Android needs a debuggable build for `run-as` (same as JetBrains).
- Large tables: only what the SQL returns is sent; a `SELECT *` without `LIMIT` on a big table can be slow over the
  CDP evaluate path. Same as JetBrains.
