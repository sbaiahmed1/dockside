# Logs

**Phase:** P1 · **Status:** done

## Goal

VS Code shows the app's JavaScript console output and uncaught errors, each with a link to the line in the
project that logged or threw it (stacks symbolicated through Metro), with a level filter, timestamps and Clear. The
native log (unified log on the iOS simulator, logcat on Android, following the app across restarts) and the Metro
and Build output are next to it. `LogService` and `NativeLogService` come from `core`; the IntelliJ `ConsoleView`
with `OpenFileHyperlinkInfo` becomes a webview list (JS logs) and pseudoterminals (native, Metro, Build).

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/logs/LogService.kt` (`LogLevel` DEBUG / LOG / INFO / WARN / ERROR,
  `LogEntry` with `location` = first project frame and `stack`; reads `Runtime.consoleAPICalled`,
  `Runtime.exceptionThrown`, `Log.entryAdded`; symbolication queued off the event collector; ANSI stripped; debugger
  notices dropped; history capped), `logs/NativeLogService.kt` (after each launch: `simctl spawn … log stream --style
  compact --level info --predicate process == "<executable>"`; `adb logcat -v time -T 1 --uid=<uid>`; physical
  iPhone message; `recentLines` for agents).
- CDP: `plugin/src/main/kotlin/dev/dockside/cdp/Symbolicator.kt` (Metro `/symbolicate`, cache, `StackFrame`,
  `isProjectSource`).
- UI: `plugin/src/main/kotlin/dev/dockside/ui/LogsPanel.kt` (actions *Clear Logs*, level combo *All levels* / *Info
  and above* / *Warnings and errors* / *Errors only*, *Show Timestamps*; `file:line` hyperlinks; up to 8 project frames
  under an error), `ui/ProcessConsoleTab.kt` (Native Logs, Metro, Build tabs), `ui/DocksideToolWindowFactory.kt`.

## Core work

- `LogService` and `NativeLogService` lose `@Service`; `NativeLogService`'s `KillableColoredProcessHandler` becomes a
  core `ManagedProcess`.
- `LogEntry` gets an `id` (monotonic) so the webview can append and trim without resending.
- File paths in `StackFrame.file` are absolute; the extension turns them into `vscode.Uri.file`.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `log.snapshot` | request | `{ minLevel?: LogLevel }` → `{ entries: LogEntry[] }` |
| `log.clear` | request | `{}` → `{}` |
| `log.nativeRecent` | request | `{ lines?: number }` → `{ lines: string[], note: string \| null }` |
| `log/entry` | event | `LogEntry` = `{ id, level, text, timestamp, location: StackFrame \| null, stack: StackFrame[] }` |
| `log/cleared` | event | `{}` |
| `log/nativeNote` | event | `{ text: string \| null }` (why there is no native log) |
| `process/started`, `process/output`, `process/exited` | event | `kind: "nativeLog"` (see [run.md](run.md)) |

`StackFrame` is `{ functionName, file, line, column, projectSource: boolean }`.

## VS Code surface

- Webview view `dockside.logs` in the panel area (next to Terminal, Problems), with a virtualized list from the
  [webview kit](../foundations/webview-ui.md): level colours from the theme (`--vscode-editorError-foreground`,
  `--vscode-editorWarning-foreground`), toolbar with *Clear*, level select, *Show Timestamps*, a text filter.
- Clicking `file:line` posts `{ open: { file, line, column } }`; the extension runs
  `vscode.window.showTextDocument(Uri.file(file), { selection: new Range(line-1, column, line-1, column) })`.
- Pseudoterminals *Dockside: Native Logs*, *Dockside: Metro*, *Dockside: Build* (shared with [run.md](run.md)).
- Commands: `dockside.showLogs`, `dockside.clearLogs`, `dockside.showNativeLogs`.
- An error row has *Copy Error* and *Fix in Chat* on hover (`dockside.copyError`, `dockside.fixInChat`; from the
  Command Palette they take the latest error). Both give the message, the project's frames (paths from the app
  folder, 1-based columns) and the current route. *Fix in Chat* opens VS Code's chat with
  `workbench.action.chat.open { query, isPartialQuery: true, attachFiles }`, attaching the line that threw when the
  stack has a frame of the project (nothing otherwise), and leaves sending to the person. The request also goes on the clipboard, because the chat command can return
  without opening a chat and without an error. WebStorm's Logs panel has the
  same two as links after each error and as toolbar actions for the latest one, from `core`'s `logs/ErrorReport.kt`.
  The JetBrains AI chat has no public way to fill in a request, so its Fix in Chat puts the request on the
  clipboard and opens the `air.chat` tool window when it is installed.
- Settings: `dockside.logs.minLevel` (`debug` | `info` | `warn` | `error`), `dockside.logs.showTimestamps`.

## Sub-features

- [x] **JS console and uncaught errors**: `console.*`, `Runtime.exceptionThrown`, `Log.entryAdded`, ANSI stripped,
  long lines capped.
  - core: `LogService` unchanged.
  - protocol: `log/entry`, `log.snapshot`.
  - extension: the webview appends entries, keeps at most the core's `MAX_ENTRIES`.
  - test: contract test with a fake runtime emitting `Runtime.consoleAPICalled`; webview unit test of rendering.
- [x] **Links to source**: each entry shows `file.tsx:line` of its first project frame; errors list up to 8 project
  frames below.
  - core: `isProjectSource` unchanged.
  - protocol: `StackFrame` in the entry.
  - extension: open at line and column; frames outside the workspace are plain text.
  - test: e2e: a fake entry's link opens the file at the right line.
- [x] **Symbolication**: stacks mapped through Metro's `/symbolicate` before the entry is shown, without holding up
  the event stream.
  - core: `Symbolicator` and the queue in `LogService` unchanged.
  - protocol: none.
  - extension: none.
  - test: `CdpParsingTest` on `core`; manual: an error's link points to the TS file, not the bundle.
- [x] **Level filter, timestamps, Clear, text filter**: levels as today; text filter added (the JetBrains console
  has its own search).
  - core: `LogService.clear`.
  - protocol: `log.clear`, `log/cleared`.
  - extension: filters run in the webview over the kept entries; settings remember the level and timestamps.
  - test: webview unit tests.
- [x] **Native logs**: unified log for the simulator (by executable), logcat by uid on Android, restarted after
  each launch; a note for a physical iPhone.
  - core: `NativeLogService` on `ManagedProcess`.
  - protocol: `process/*` with `kind: "nativeLog"`, `log/nativeNote`, `log.nativeRecent`.
  - extension: *Dockside: Native Logs* pseudoterminal, created on first output, cleared per process.
  - test: manual on both platforms; the e2e checks a `process/started` of kind `nativeLog` after Run.
- [x] **Metro and Build tabs**: see [run.md](run.md) (same pseudoterminals).
  - core: —
  - protocol: —
  - extension: `dockside.showMetroOutput`, `dockside.showBuildOutput`.
  - test: covered in [run.md](run.md).

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md), [foundations/daemon-protocol.md](../foundations/daemon-protocol.md),
  [foundations/webview-ui.md](../foundations/webview-ui.md) (virtualized list),
  [foundations/editor-integration.md](../foundations/editor-integration.md) (open file at line),
  [foundations/settings.md](../foundations/settings.md).
- [run.md](run.md) (processes, launched state).

## Acceptance

On `examples/expo-app`, iOS simulator then Android emulator:

1. Run App. The Logs view shows the app's startup logs.
2. Add `console.warn('dockside check')` in `examples/expo-app/src/app/index.tsx`, save: a yellow entry appears with
   `index.tsx:<line>`; clicking it opens the file on that line.
3. Open `/shop/crash` (Router or deep link `expoapp://shop/crash`): a red entry for the render error, with project
   frames in `examples/expo-app/src/app/shop/crash.tsx`.
4. Choose *Errors only*: the warning disappears; *Show Timestamps* adds times; *Clear* empties the list.
5. *Dockside: Native Logs* shows the unified log (iOS) or logcat (Android) of the app; relaunch the app: the native
   log follows it.

## Gaps, risks, open questions

- A webview list for logs versus an `OutputChannel` (`LogOutputChannel` has levels but no clickable `file:line`
  apart from VS Code's own link detection, which works on absolute paths only). The webview is chosen for links
  and filters; the cost is a custom list. Revisit if VS Code's terminal link provider
  (`registerTerminalLinkProvider`) would let a pseudoterminal do it with less code.
- Very chatty apps: `log/entry` per line over JSON-RPC may be heavy; batch entries every 50 ms in the daemon.
- Settled: the daemon keeps the names it already had: `log.get` (entries, and the native note) and the batched
  event `log/entries` (100 ms), gated by `events.subscribe` so lines cost nothing while no Logs tab is open. Entries
  carry no `id`: the webview appends what comes after its `log.get` and trims to 5 000, like the core.
- Settled: the panel layout replaced the separate view and pseudoterminals. Logs is a tab in the panel's Data group,
  Native Logs a tab in its Output group (the same output view as Metro and Build), and *Dockside: Native Logs* is a
  terminal on request (`dockside.openOutputInTerminal`).
- Settled: the level and *Show Timestamps* are kept with the panel's state (`vscode.setState`), not as settings:
  they are a view's state, like the tab chosen.
- Settled: links open in an editor group that does not hold the Dockside panel (`dockside.openSource`), so the panel
  stays in view.

## Progress notes

Done on `feature/vscode-logs`:

- core: `LogService` reads an error logged with `console.error` (React's render errors come that way, through
  `ExceptionsManager`): it fetches the error's full `stack` with `Runtime.getProperties`, takes its frames instead of
  the console call's (which only point at React Native's own files), and shows the error's first line in place of
  the object preview. The JetBrains plugin gets the fix too. `CdpParsingTest` covers the stack parsing and the
  error detection.
- daemon: process kind `nativeLog` (no log file) follows `NativeLogService.process`; `log.get` returns the native
  note and `log/nativeNote` sends its changes.
- extension: `webview/logs/LogsView.tsx` (Clear, level, timestamps, text filter, count, `file:line` links, up to 8
  project frames under an error), `webview/logs/filter.ts` (unit tested), the Native Logs output tab and terminal,
  and the commands `dockside.showLogs`, `dockside.clearLogs`, `dockside.showNativeLogs`, `dockside.openSource`.
- Integration checks: a link opens the file beside the panel at its line and column. Opt-in on a device
  (`DOCKSIDE_E2E_DEVICE`): after Run, a `nativeLog` process runs and writes output; a `console.warn` added to
  `index.tsx` arrives as a warning located on its line; opening `expoapp://shop/crash` gives an error with project
  frames in `shop/crash.tsx`.
- Acceptance, 2026-12-09: the device checks passed on the iPhone 17 simulator (unified log by executable) and the
  Android emulator, API 37 (`logcat --uid`). By hand in VS Code on the iPhone 17: the startup log, the yellow
  warning linking to `index.tsx:33` (opened beside the panel on that line), the render error with
  `at ReceiptView crash.tsx:7` (LogBox shows `crash.tsx (7:55)`), *Errors only* (2 of 5), timestamps, Clear, and the
  Native Logs tab following the app.

Not done: an object logged without a preview shows as `Object` (as in the JetBrains plugin); relaunching the app by
hand to see the native log follow it was not checked separately (the native log restarts with each Run).
