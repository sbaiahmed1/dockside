// The Metro, Build and Native Logs terminals: pseudoterminals that show the daemon's processes, ANSI colours included
// (docs/vscode/run-debug/run.md, "Build and Metro output").
import * as vscode from 'vscode';
import type { MetroStatus, ProcessExited, ProcessKind, ProcessOutput, ProcessStarted } from '../protocol/generated';
import { DIM, OutputBuffer, RESET } from './OutputBuffer';

const NAMES: Record<ProcessKind, string> = { metro: 'Dockside: Metro', build: 'Dockside: Build', nativeLog: 'Dockside: Native Logs' };
const ICONS: Record<ProcessKind, string> = { metro: 'server-process', build: 'tools', nativeLog: 'output' };
const EMPTY: Record<ProcessKind, string> = {
  metro: 'The bundler Dockside starts shows its output here. Run the app to start it.\n',
  build: 'Native builds show their output here. Run the app to build it.\n',
  nativeLog: 'The app\'s native log (unified log on iOS, logcat on Android) shows here once the app is launched.\n',
};

/**
 * The output of one kind of process, kept since the process started. The panel's Metro or Build tab shows it;
 * a terminal can show it too, created when asked for, and again after the developer closes it.
 */
export class ProcessTerminal implements vscode.Disposable {
  private readonly buffer = new OutputBuffer();
  private readonly written = new vscode.EventEmitter<string>();
  /** Each piece of text added (with the escape codes that clear it when a process starts). */
  readonly onDidWrite = this.written.event;
  private terminal?: vscode.Terminal;
  private writer?: vscode.EventEmitter<string>;
  private open = false;
  /** The current process; output of an older one is dropped. */
  processId?: string;
  logFile?: string;

  constructor(readonly kind: ProcessKind) {
    this.buffer.append(DIM + EMPTY[kind] + RESET);
  }

  started(p: ProcessStarted): void {
    this.processId = p.id;
    this.logFile = p.logFile;
    this.write(this.buffer.reset(`${DIM}$ ${p.commandLine}${RESET}\n\n`));
  }

  output(p: ProcessOutput): void {
    if (p.id !== this.processId || p.stream === 'system') return;
    this.write(this.buffer.append(p.text));
  }

  exited(p: ProcessExited): void {
    if (p.id !== this.processId) return;
    const how = p.exitCode == null ? 'stopped' : `exited with code ${p.exitCode}`;
    this.write(this.buffer.append(`\n${DIM}Process ${how}.${RESET}\n`));
  }

  /** A note in place of a process's output (a reused bundler, no build needed). */
  note(text: string): void {
    this.processId = undefined;
    this.write(this.buffer.reset(`${DIM}${text}${RESET}\n`));
  }

  /** Adds a line under the current output. */
  line(text: string): void {
    this.write(this.buffer.append(`${DIM}${text}${RESET}\n`));
  }

  show(preserveFocus = true): void {
    if (!this.terminal) {
      const writer = (this.writer = new vscode.EventEmitter<string>());
      this.terminal = vscode.window.createTerminal({
        name: NAMES[this.kind],
        iconPath: new vscode.ThemeIcon(ICONS[this.kind]),
        isTransient: true,
        pty: {
          onDidWrite: writer.event,
          open: () => {
            this.open = true;
            writer.fire(this.buffer.text());
          },
          close: () => this.closed(),
        },
      });
    }
    this.terminal.show(preserveFocus);
  }

  /** Everything kept, for a view that opens now. */
  text(): string {
    return this.buffer.text();
  }

  owns(terminal: vscode.Terminal): boolean {
    return terminal === this.terminal;
  }

  closed(): void {
    this.open = false;
    this.terminal = undefined;
    this.writer?.dispose();
    this.writer = undefined;
  }

  private write(text: string): void {
    this.written.fire(text);
    if (this.open) this.writer?.fire(text);
  }

  dispose(): void {
    this.terminal?.dispose();
    this.closed();
    this.written.dispose();
  }
}

export class ProcessTerminals implements vscode.Disposable {
  readonly metro = new ProcessTerminal('metro');
  readonly build = new ProcessTerminal('build');
  readonly nativeLog = new ProcessTerminal('nativeLog');
  private readonly all = [this.metro, this.build, this.nativeLog];
  private readonly closeListener = vscode.window.onDidCloseTerminal((t) => {
    for (const term of this.all) if (term.owns(t)) term.closed();
  });

  of(kind: ProcessKind): ProcessTerminal {
    return kind === 'metro' ? this.metro : kind === 'build' ? this.build : this.nativeLog;
  }

  started(p: ProcessStarted): void {
    this.of(p.kind).started(p);
  }

  output(p: ProcessOutput): void {
    for (const t of this.all) t.output(p);
  }

  exited(p: ProcessExited): void {
    for (const t of this.all) t.exited(p);
  }

  metroChanged(status: MetroStatus): void {
    if (status.external && status.note) this.metro.note(status.note);
  }

  /** Why the app has no native log (a physical iPhone…); shown in place of it. */
  nativeNote(text: string | null | undefined): void {
    if (text) this.nativeLog.note(text);
  }

  dispose(): void {
    this.closeListener.dispose();
    this.all.forEach((t) => t.dispose());
  }
}
