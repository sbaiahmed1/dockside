# Logs

**Phase:** P1 · **Status:** not started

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
- Settings: `dockside.logs.minLevel` (`debug` | `info` | `warn` | `error`), `dockside.logs.showTimestamps`.

## Sub-features

- [ ] **JS console and uncaught errors**: `console.*`, `Runtime.exceptionThrown`, `Log.entryAdded`, ANSI stripped,
  long lines capped.
  - core: `LogService` unchanged.
  - protocol: `log/entry`, `log.snapshot`.
  - extension: the webview appends entries, keeps at most the core's `MAX_ENTRIES`.
  - test: contract test with a fake runtime emitting `Runtime.consoleAPICalled`; webview unit test of rendering.
- [ ] **Links to source**: each entry shows `file.tsx:line` of its first project frame; errors list up to 8 project
  frames below.
  - core: `isProjectSource` unchanged.
  - protocol: `StackFrame` in the entry.
  - extension: open at line and column; frames outside the workspace are plain text.
  - test: e2e: a fake entry's link opens the file at the right line.
- [ ] **Symbolication**: stacks mapped through Metro's `/symbolicate` before the entry is shown, without holding up
  the event stream.
  - core: `Symbolicator` and the queue in `LogService` unchanged.
  - protocol: none.
  - extension: none.
  - test: `CdpParsingTest` on `core`; manual: an error's link points to the TS file, not the bundle.
- [ ] **Level filter, timestamps, Clear, text filter**: levels as today; text filter added (the JetBrains console
  has its own search).
  - core: `LogService.clear`.
  - protocol: `log.clear`, `log/cleared`.
  - extension: filters run in the webview over the kept entries; settings remember the level and timestamps.
  - test: webview unit tests.
- [ ] **Native logs**: unified log for the simulator (by executable), logcat by uid on Android, restarted after
  each launch; a note for a physical iPhone.
  - core: `NativeLogService` on `ManagedProcess`.
  - protocol: `process/*` with `kind: "nativeLog"`, `log/nativeNote`, `log.nativeRecent`.
  - extension: *Dockside: Native Logs* pseudoterminal, created on first output, cleared per process.
  - test: manual on both platforms; the e2e checks a `process/started` of kind `nativeLog` after Run.
- [ ] **Metro and Build tabs**: see [run.md](run.md) (same pseudoterminals).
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
