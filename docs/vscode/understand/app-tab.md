# App tab

**Phase:** P3 · **Status:** done

## Goal

In VS Code, an App view lists the commands and panels the running app registered with `command()` and `panel()`
from `dockside-preview`: the app's own debugging tools ("Fill the cart", "Log in as the test user"; the cart, the
feature flags, the current user). A command shows a form built from its typed arguments (text, number, checkbox,
or a choice list) and **Run** shows what it returned; a panel shows its data as a JSON tree with **Read Again**.
Double-clicking an entry opens the line that registered it. The same commands and panels are given to AI agents
through the MCP tools. Same as the JetBrains App tab; in VS Code, commands can also be run from the Command Palette
through a QuickPick.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/apptools/AppToolsService.kt` (`AppArg` (string / number / boolean,
  default, description, choices), `AppCommand`, `AppPanel`, `AppTools`, `AppResult`; `list()` (evaluates
  `globalThis.__DOCKSIDE_APP__.list()`, maps each `callSite` through `StackParsing` and the symbolicator),
  `run(command, args)` (notes "Command: name" on the Timeline's App lane), `read(panel)`, `call()` (`start(...)`
  returns a ticket, then `take(ticket)` polled from 50 ms up to 500 ms, 60 s timeout, since Hermes does not await
  promises in an evaluation), `parse(raw)`, `answer(text, key)`, `value(arg, text)`).
- App side: `packages/preview/tools.js` (`command`, `panel`, `globalThis.__DOCKSIDE_APP__` with `list`, `start`,
  `take`; `callSite`, `normalizeArgs`, `toJson`; no-ops in release builds) and its types in
  `packages/preview/index.d.ts` (`CommandArg`, `CommandOptions`, `command`, `panel`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/AppToolsPanel.kt`: **Refresh**; the list ("name  Command|Panel"
  and description; empty text "No commands or panels — Register them in the app with command() and panel() from
  dockside-preview" or "Run the app to see its commands and panels"); a form per argument (`JBCheckBox` for
  boolean, `ComboBox` for choices, text otherwise); **Run** / **Read Again**; result as a JSON tree ("Nothing
  returned"); status "Running…" / "Reading…"; refreshes when the runtime connects; double-click opens the
  registering line through `InspectorService.open`.
- MCP: `rn_app_tools`, `rn_app_command`, `rn_app_panel` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`.
- Tests: `plugin/src/test/kotlin/dev/dockside/apptools/AppToolsTest.kt`.

## Core work

- Move `apptools/AppToolsService.kt` into `core`: replace `@Service` + `Project` with `DocksideContext`; it depends on
  core `RuntimeBridge` (evaluate, symbolicator), `StackParsing` (from `inspector/InspectorService.kt`, which has to
  move its pure parser to `core` first) and `TimelineService.note`.
- `dockside-preview` (`packages/preview`) is unchanged.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `appTools.list` | request | `{}` → `{ commands: AppCommand[], panels: AppPanel[] } \| null` (null: app not connected) |
| `appTools.run` | request | `{ name: string, args: Record<string, string \| number \| boolean> }` → `AppResult` |
| `appTools.read` | request | `{ name: string }` → `AppResult` |
| `appTools.parseArg` | request | `{ command: string, arg: string, text: string }` → `{ value: string \| number \| boolean \| null }` (as `AppToolsService.value`; or done in the webview, see open questions) |

`AppCommand` = `{ name, description, args: { name, type: "string" | "number" | "boolean", default?, description,
choices: string[] }[], location?: SourceLocation }`; `AppPanel` = `{ name, description, location?: SourceLocation }`;
`AppResult` = `{ value?: unknown, error?: string }`.

The view refreshes on the runtime's connect event (`runtime/state` from `foundations/daemon-protocol.md`).

## VS Code surface

- An **App** webview view in the `dockside` container: list on the left, form or panel data on the right, the
  result as a JSON tree (webview kit).
- Commands: `dockside.refreshAppTools` (view title), `dockside.runAppCommand` (Command Palette: QuickPick of the
  app's commands with descriptions, then one `showInputBox` / QuickPick per argument (booleans and choices as
  QuickPick), the result shown in the App view), `dockside.readAppPanel` (QuickPick of panels).
- Webview → extension: `openLocation { file, line, column }` → `vscode.window.showTextDocument` with a `Range`.
- No settings.

## Sub-features

- [x] **List commands and panels** with descriptions, and where each was registered (symbolicated).
  - core: `AppToolsService.list()`.
  - protocol: `appTools.list`.
  - extension: list with the two empty texts; refresh on connect and **Refresh**.
  - test: `AppToolsTest.kt` in `core` (`parse`); protocol contract test with a fake evaluate.
  - done: `AppToolsDomain` answers `appTools.list` with `{ commands, panels }` or `{ error }`; the tab lists both
    with "Command" / "Panel" and the description, and shows "Run the app to see its commands and panels" or "No
    commands or panels" with the `command()` / `panel()` hint.
- [x] **Argument form**: text, number, checkbox, choice list; defaults filled in; a value that does not fit the
      type is refused.
  - core: `value(arg, text)`.
  - extension: form in the webview; the same rules in the QuickPick flow.
  - test: core tests of `value`; webview unit test of the form for "Fill the cart" (two numbers with defaults).
  - done: text, number, checkbox and choice fields with defaults; `argError` in `apptools/args.ts` mirrors core
    `value()`, and the daemon checks again ("items must be a number.").
- [x] **Run a command** and show what it returned (or its error); long commands are waited for up to 60 s; the run
      is noted on the Timeline.
  - core: `run`, `call` (ticket polling), `TimelineService.note`.
  - protocol: `appTools.run`.
  - extension: **Run**, "Running…", the result as a JSON tree or "Nothing returned"; errors in the error colour.
  - test: core test of `answer` (ok / error / unreadable); by hand with a slow command.
  - done: **Run**, "Running…", the result as the State JSON tree (two levels open), "Done." / "Nothing returned";
    errors in the error colour; the Timeline's App lane gets "Command: name".
- [x] **Read a panel** and **Read Again**.
  - core: `read`.
  - protocol: `appTools.read`.
  - extension: JSON tree, "Reading…".
  - test: core test with a fake ticket answer.
  - done: selecting a panel reads it; **Read Again**; "Reading…".
- [x] **Open where it was registered**: double-click an entry.
  - extension: `openLocation`.
  - test: `@vscode/test-electron` test with a recorded location.
  - done: double-click or Enter on an entry runs `dockside.openSource` at the symbolicated line.
- [x] **Command Palette access**: run a command or read a panel without the view.
  - extension: `dockside.runAppCommand`, `dockside.readAppPanel`.
  - test: `@vscode/test-electron` test with stubbed QuickPick answers.
  - done: "Dockside: Run App Command…" asks for each argument (QuickPick for booleans and choices, an input box
    with validation otherwise) and shows the result in the App tab; "Dockside: Read App Panel…" likewise.
- [x] **MCP tools `rn_app_tools`, `rn_app_command`, `rn_app_panel`** keep working when VS Code hosts the daemon.
  - done: they live in core and call the same `AppToolsService`.

## Depends on

- [../foundations/core-extraction.md](../foundations/core-extraction.md) (`runtime`, `StackParsing`),
  [../foundations/daemon-protocol.md](../foundations/daemon-protocol.md), [../foundations/webview-ui.md](../foundations/webview-ui.md)
  (form controls, JSON tree), [../foundations/extension-shell.md](../foundations/extension-shell.md),
  [../foundations/testing.md](../foundations/testing.md).
- [../run-debug/run.md](../run-debug/run.md) (connected app), [timeline.md](timeline.md) (App lane note).

## Acceptance

On `examples/expo-app`, on the iOS simulator and then the Android emulator, with the shop open (it imports
`src/shop/dev-tools.ts`):

1. The App view lists the commands "Fill the cart", "Empty the cart", "Set favourites" and the panels "Cart",
   "Orders", "Launches", with their descriptions.
2. "Fill the cart": the form shows `items` 3 and `price` 4.5; **Run**: the result shows `lines` and `total`; the
   cart badge on the device changes. Typing "abc" in `items` is refused.
3. "Cart" → **Read Again** after "Empty the cart": the count is 0.
4. Double-click "Orders": `src/shop/dev-tools.ts` opens at its `panel(` line.
5. Command Palette → "Dockside: Run App Command" → "Set favourites" with `1,2`: the App view shows `{ ids: [1, 2] }`.
6. The Timeline's App lane shows "Command: Fill the cart".

## Settled during the work

- App is the **App** tab of the Dockside panel (Data group), not a view of its own: a list and a detail pane side by
  side, stacked when the panel is narrower than 520 px.
- No `appTools.parseArg`: the daemon reads the typed text with core `value()` in `appTools.run`, and the webview and
  the palette check it first with the same rules (`apptools/args.ts`), so a wrong value never makes a round trip.
- The protocol answers `{ commands, panels }` or `{ error }`, and `appTools.run` / `appTools.read` answer
  `{ ok, value, error }` with the value as JSON text, like the other domains.
- The tab refreshes when `debugger/state` reports the app can be attached, and again 2.5 s later, since the app
  registers its tools after the bundle runs; it clears the list when the app goes away.
- The palette collects the arguments and posts them to the tab (`view/appTools` event); the tab keeps the action
  until it is mounted.
- The result tree is the Storage / State `Fields` tree.

## Acceptance results

- **Integration** (`@vscode/test-electron`, check "lists the shop's commands and panels, runs one from the palette,
  and opens where it was registered"): iOS (iPhone 17) 18 passed, 26 skipped by the usual filter, 0 failed; Android
  (Medium_Phone_API_37.0) the same.
  - Step 1: 3 commands and 3 panels with their descriptions.
  - Step 2: "Fill the cart" → `{ lines: 3, total: 13.5 }`; `abc` for `items` is refused.
  - Step 3: Cart reads 3, then 0 after "Empty the cart".
  - Step 4: Orders opens `src/shop/dev-tools.ts` at line 42, its `panel('Orders'` line.
  - Step 5: the palette (stubbed QuickPick and input box) runs "Set favourites" with `1,2`.
  - Step 6: the App lane holds "Command: Fill the cart", "Command: Empty the cart", "Command: Set favourites".
- **By hand** (iOS, dark theme, VS Code 1.149.1): the list fills in by itself once Run connects the app; "Fill the
  cart" shows `items` 3 and `price` 4.5 with their hints; `abc` shows "items must be a number." in red; `items` 2 →
  "Done." with `lines: 2`, `total: 9`; selecting Cart reads count 2, total 9 with the lines unfolded; a double-click
  on Orders opens `dev-tools.ts` at Ln 42. In the narrow side bar the list stacks above the details.

## Gaps, risks, open questions

- A slow command (up to 60 s) was not tried by hand; the example app has none.
- Choice-list and checkbox fields are not in the example app; they are covered by the unit tests only.
- The plugin's tests and runIde were not run while WebStorm was open; `:plugin:compileKotlin` passes.
- Storage: a `dockside-storage:` editor tab that VS Code restores after a window restart shows "file was not found"
  until the Storage tab lists the stores again.
