# Storage

**Phase:** P3 · **Status:** done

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

- [x] **List the stores and databases**: Async Storage, each MMKV store (ids found from the device's `mmkv`
      folder), SecureStore keys the app used, expo-sqlite databases (from the app and the device folder).
  - core: `StorageService.list()` and `deviceFiles`.
  - protocol: `storage.list`.
  - extension: picker with counts; status "No Async Storage, MMKV, SecureStore or expo-sqlite in the app." when empty.
  - test: core test with a fake bridge and fake device listing (iOS folder and Android `run-as` output).
  - done: `storage.list` (`StorageDomain`) over the existing core `StorageService`; the picker counts entries. The core
    fake-bridge test was not written (see Gaps); the integration test lists the stores on both platforms.
- [x] **Key-value table and details**: Key / Value / Type; the same key stays selected after a refresh; the value
      as a JSON tree with JSON-in-strings decoded ("JSON string") or as Raw; title with store, type and size.
  - extension: table + details pane from the webview kit; size formatting as `NetworkPanel.formatSize`.
  - test: webview unit test on a recorded `storage.list` payload, including a redux-persist value.
  - done: `webview/storage/StorageView.tsx` with `src/storage/values.ts` (size, meta, cells); the tree is the State
    one (`StateTree`), with Tree / Raw / Copy. `test/unit/storageValues.test.ts` covers the redux-persist decoding.
- [x] **Add, edit, delete keys** (SecureStore: look up a key by name).
  - core: `set`, `watchSecureKey`; `StorageValues.save`.
  - protocol: `storage.set`, `storage.watchSecureKey`.
  - extension: input boxes, the `dockside-storage:` editor, modal confirm; double-click a value edits it.
  - test: core unit test of the compact rule (compact stays compact, pretty stays pretty, plain text unchanged);
    `@vscode/test-electron` test that saving the virtual document sends `storage.set`.
  - done: `StorageValues` in core (`StorageValuesTest`), `storage.set` with `original` applies it in the daemon;
    `src/storage/StorageControl.ts` is the `dockside-storage:` file system and the four commands. The integration
    test edits `user` in an editor tab, saves it and reads it back compact.
- [x] **SQLite browser**: tables and views from `sqlite_master` (first one opened), a click shows the first 100 rows,
      NULL greyed, numbers right, the selected row as fields with JSON cells unfolding.
  - core: `query`.
  - protocol: `storage.query`.
  - extension: tables list, table renderer, row details as fields.
  - test: protocol test against a fixture database answered by a fake bridge.
  - done: `storage.query`; tables list, rows table (NULL greyed, numbers right) and the row as fields in the tree.
    Tested against the example app's `lab.db` (integration), not a fake bridge.
- [x] **SQL box**: any statement; "N row(s)" for a query, "N row(s) changed" for a write, "SQL error: …".
  - extension: input + **Run** (Enter runs).
  - test: webview unit test of the status texts.
  - done: `queryStatus` (unit test); the daemon answers "SQL error: …" (DaemonTest and integration).
- [x] **MCP tools `rn_storage` and `rn_sqlite`** keep working when VS Code hosts the daemon.
  - done: they still call `StorageService`; only its `set` gained a `(kind, id, key, value)` overload.
- [x] **The app's files**: **Files** in the picker lists the app's folders (documents, caches, temporary files) with
      size and date. A folder opens in the table, a file in the editor as a read-only copy, and **Save File As…** copies
      it to this computer. The app need not run, and nothing on the device is changed.
  - core: `AppFiles`: a simulator's app folder is on the Mac; on Android `run-as` lists and reads it, for debug builds
    only. Not on a physical iPhone. Paths and links that lead out of the app's folder are refused.
  - protocol: `storage.files` (one folder), `storage.copyFile` (to a path, or to Dockside's temporary folder). A list
    names its `source`, the device and app; a copy asked with it is refused once another device or app is shown. Both
    editors list the files anew when another device is selected.
  - extension: `dockside.openAppFile` and `dockside.saveAppFile`, also in a file's context menu.
  - agents: `rn_app_files`, left out of the list (`rn_more_tools`), returns a folder, a file's text, or where its copy is.
    Secrets are hidden in the text and in a copy of text; any other file that holds one is not copied.
  - test: `AppFilesTest`, `DaemonTest`, `storageValues.test.ts`, and the integration check copies `lab.db`.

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

## Settled during the work

- Storage is the **Storage** tab of the Dockside panel (Data group), not a view of its own. Its toolbar holds
  **Refresh**, **Add**, **Edit Value** and **Delete**, then the source picker; a status line under it.
- The compact-or-pretty rule is `StorageValues` in core. The daemon applies it when `storage.set` carries the
  `original` text, and refuses broken JSON with "This is no longer valid JSON" before it needs the app. The rule
  changed in one way, in both IDEs: a value stored pretty is now saved as written, not re-indented.
- The protocol answers `{ stores, databases }` or `{ error }`, and `storage.set` / `storage.query` answer with an
  `error` text rather than failing, like the other domains.
- The `dockside-storage:` file system reports any path it cannot parse as a folder, because VS Code checks the
  parent folders before it writes a file.
- Commands run from the palette or the view title ask the tab for the selected key (`view/storage` event); the row's
  context menu passes the key through `data-vscode-context`.
- The JSON tree is the State one, so **Copy Value** and **Copy Path** come with it.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "finds StorageLab's stores, edits a value in an editor, and runs SQL
  on its database"): iOS (iPhone 17) 17 passed, 26 skipped by the usual filter, 0 failed; Android
  (Medium_Phone_API_37.0) the same.
  - Step 1: iOS lists Async Storage (3), MMKV · mmkv.default (3), MMKV · cache (1), MMKV · shop-settings (2),
    SecureStore (keys the app used) (1) and `lab.db`; Android lists Async Storage (4) and `lab.db` and `shop.db`
    (found with `run-as`).
  - Step 3: `user` opens indented in an editor, `plan` changed and saved, stored as `{"name":"Ada","plan":"team"}`;
    writing broken JSON is refused.
  - Step 4: `dockside.e2e` added then removed; SecureStore `token` looked up → `secret-123`.
  - Step 5: `lab.db` lists `notes`, 2 rows; an `UPDATE` reports 1 row changed; a bad statement gives "SQL error: …".
- **By hand** (iOS, dark theme, VS Code 1.149.1): the Storage tab lists Async Storage with JSON values summarised on
  one line; selecting `user` shows "user · Async Storage · 28 B" and the tree; a double-click opens `user.json` in an
  editor tab (breadcrumb `asyncStorage › - › user.json`, JSON mode). Picking `SQLite · lab.db` shows the `notes`
  table, "2 row(s)", ids aligned right and the SQL box filled with `SELECT * FROM "notes" LIMIT 100`.
- Step 2 (redux-persist "JSON string") is not in the example app; the decoding is covered by the unit test only.

## Gaps, risks, open questions

- Webview context menus (**Edit Value**, **Delete Key** on a row) are native menus that argent cannot see: not
  checked by hand.
- No core test with a fake bridge for `list` / `deviceFiles`; covered by the integration run on both platforms.
- The webview's `editable` uses `JSON.parse`, so integers past 2^53 lose precision in the indented text; the daemon
  saves the edited text, so this only matters when such a number is edited.
- The plugin's `ValueEditDialog` now uses `StorageValues`; `:plugin:compileKotlin` passes, but its tests and runIde
  were not run while WebStorm was open.

- The `FileSystemProvider` editor is an assumption: check that `writeFile` on save, read-only fallback for
  SecureStore when the app refuses, and closing the tab after the app reloads behave well (not verified). Simpler
  fallback: a JSON editor inside the webview (no highlighting from VS Code).
- Android needs a debuggable build for `run-as` (same as JetBrains).
- Large tables: only what the SQL returns is sent; a `SELECT *` without `LIMIT` on a big table can be slow over the
  CDP evaluate path. Same as JetBrains.
