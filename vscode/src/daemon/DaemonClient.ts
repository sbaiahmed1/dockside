// Starts the daemon, says hello, restarts it when it stops unexpectedly, and stops it with the window
// (docs/vscode/foundations/extension-shell.md, "Daemon lifecycle").
import { ChildProcess, spawn } from 'node:child_process';
import * as fs from 'node:fs';
import * as vscode from 'vscode';
import { PROTOCOL_VERSION, type HelloResult, type SettingsParams } from '../protocol/generated';
import { ErrorCodes, RpcConnection, RpcError } from '../rpc/connection';
import { FLAVOR_KEY } from '../flavors/Flavors';
import { prepareBundle, HEALTHY_AFTER_MS, RESTART_DELAYS_MS, resolveLaunch } from './launch';

export type DaemonState =
  | { kind: 'stopped' }
  | { kind: 'starting' }
  | { kind: 'running'; connection: RpcConnection; hello: HelloResult; pid: number }
  | { kind: 'failed'; message: string };

export class DaemonClient implements vscode.Disposable {
  private process?: ChildProcess;
  private current: DaemonState = { kind: 'stopped' };
  private readonly changed = new vscode.EventEmitter<DaemonState>();
  readonly onDidChangeState = this.changed.event;
  private crashes = 0;
  private restartTimer?: NodeJS.Timeout;
  private stopping = false;

  constructor(
    private readonly context: vscode.ExtensionContext,
    private readonly folder: vscode.WorkspaceFolder,
    private readonly output: vscode.OutputChannel,
    /** Binds the reverse requests on each new connection, before hello. */
    private readonly bind: (connection: RpcConnection) => vscode.Disposable,
  ) {}

  get state(): DaemonState {
    return this.current;
  }

  /** The connection, or an error the caller can show. */
  get connection(): RpcConnection {
    if (this.current.kind !== 'running') throw new RpcError(ErrorCodes.internalError, 'The Dockside daemon is not running.');
    return this.current.connection;
  }

  async start(): Promise<void> {
    if (this.current.kind === 'starting' || this.current.kind === 'running') return;
    this.stopping = false;
    this.setState({ kind: 'starting' });
    const config = vscode.workspace.getConfiguration('dockside', this.folder);
    const dataDir = vscode.Uri.joinPath(this.context.globalStorageUri, 'daemon').fsPath;
    const logDir = this.context.logUri.fsPath;
    fs.mkdirSync(dataDir, { recursive: true });
    fs.mkdirSync(logDir, { recursive: true });
    let launch;
    try {
      prepareBundle(this.context.extensionPath);
      launch = resolveLaunch(this.context.extensionPath, {
        daemonPath: config.get<string>('daemon.path', ''),
        javaHome: config.get<string>('daemon.javaHome', ''),
        jvmArgs: config.get<string[]>('daemon.jvmArgs', []),
      }, { dataDir, logDir });
    } catch (e) {
      this.fail((e as Error).message);
      return;
    }
    this.output.appendLine(`Starting ${launch.command} ${launch.args.join(' ')}`);
    const started = Date.now();
    const child = spawn(launch.command, launch.args, { env: launch.env, cwd: this.folder.uri.fsPath, stdio: ['pipe', 'pipe', 'pipe'] });
    this.process = child;
    child.stderr!.setEncoding('utf8');
    child.stderr!.on('data', (text: string) => this.output.append(text));
    const connection = new RpcConnection(child.stdout!, child.stdin!);
    const bindings = this.bind(connection);
    child.on('error', (e) => this.output.appendLine(`The daemon could not start: ${e.message}`));
    child.on('exit', (code, signal) => {
      bindings.dispose();
      connection.close();
      if (this.process === child) this.process = undefined;
      this.output.appendLine(`The daemon stopped (${signal ?? `exit code ${code}`}).`);
      if (this.stopping) {
        this.setState({ kind: 'stopped' });
        return;
      }
      if (code === 3) {
        this.fail('This version of the Dockside daemon does not match the extension. Reinstall the extension.');
        return;
      }
      if (Date.now() - started > HEALTHY_AFTER_MS) this.crashes = 0;
      this.scheduleRestart();
    });
    const sent = settingsOf(config);
    try {
      const hello = await connection.request('daemon.hello', {
        protocol: PROTOCOL_VERSION,
        client: { name: 'vscode', version: vscode.version },
        root: this.folder.uri.fsPath,
        settings: { ...sent, flavor: this.context.workspaceState.get<string>(FLAVOR_KEY) },
        os: process.platform,
      });
      if (this.process !== child) return;
      this.output.appendLine(`Daemon ${hello.daemonVersion} ready in ${Date.now() - started} ms (pid ${child.pid}; ${hello.capabilities.join(', ')})`);
      for (const p of hello.problems ?? []) this.output.appendLine(`Problem: ${p}`);
      this.setState({ kind: 'running', connection, hello, pid: child.pid! });
      // A setting changed while it started: extension.ts sends changes to a running daemon only.
      const settings = settingsOf(vscode.workspace.getConfiguration('dockside', this.folder));
      if (JSON.stringify(settings) !== JSON.stringify(sent)) {
        await connection.request('settings.update', { settings }).catch((e: Error) => this.output.appendLine(`The settings did not reach the daemon: ${e.message}`));
      }
    } catch (e) {
      if (this.process !== child) return;
      const message = e instanceof RpcError && e.code === ErrorCodes.protocolMismatch
        ? `The Dockside daemon speaks another protocol version: ${e.message}`
        : `The Dockside daemon did not start: ${(e as Error).message}`;
      this.output.appendLine(message);
      if (e instanceof RpcError && e.code === ErrorCodes.protocolMismatch) {
        this.stopping = true;
        this.fail(message);
      }
      child.kill();
    }
  }

  /** Sends `daemon.shutdown`, then kills the process if it is still there after [graceMs]. */
  async stop(graceMs = 3000): Promise<void> {
    this.stopping = true;
    clearTimeout(this.restartTimer);
    const child = this.process;
    if (!child) {
      this.setState({ kind: 'stopped' });
      return;
    }
    const exited = new Promise<void>((resolve) => child.once('exit', () => resolve()));
    if (this.current.kind === 'running') {
      this.current.connection.request('daemon.shutdown', {}).catch(() => undefined);
    } else {
      child.kill();
    }
    const timer = setTimeout(() => child.kill('SIGKILL'), graceMs);
    await exited;
    clearTimeout(timer);
  }

  async restart(): Promise<void> {
    await this.stop();
    this.crashes = 0;
    await this.start();
  }

  showLog(): void {
    this.output.show(true);
  }

  private scheduleRestart(): void {
    const delay = RESTART_DELAYS_MS[this.crashes];
    if (delay === undefined) {
      this.fail('The Dockside daemon keeps stopping.');
      void vscode.window.showErrorMessage('The Dockside daemon keeps stopping.', 'Restart', 'Show Log').then((choice) => {
        if (choice === 'Restart') void this.restart();
        if (choice === 'Show Log') this.showLog();
      });
      return;
    }
    this.crashes++;
    this.setState({ kind: 'starting' });
    this.output.appendLine(`Restarting the daemon in ${delay / 1000} s (try ${this.crashes} of ${RESTART_DELAYS_MS.length}).`);
    this.restartTimer = setTimeout(() => {
      this.current = { kind: 'stopped' };
      void this.start();
    }, delay);
  }

  private fail(message: string): void {
    this.setState({ kind: 'failed', message });
  }

  private setState(state: DaemonState): void {
    this.current = state;
    this.changed.fire(state);
  }

  dispose(): void {
    void this.stop();
    this.changed.dispose();
  }
}

/**
 * The project settings `daemon.hello` and `settings.update` carry (docs/vscode/foundations/settings.md): all of
 * them each time, so a setting put back to its default reaches the daemon too.
 */
export function settingsOf(config: vscode.WorkspaceConfiguration): SettingsParams {
  return {
    appRoot: config.get<string>('app.root', ''),
    buildMode: config.get<SettingsParams['buildMode']>('build.mode', 'auto'),
    metroPort: config.get<number>('metro.port', 0),
    useFingerprintCache: config.get<boolean>('build.fingerprintCache', true),
    customIosBuild: config.get<string>('build.iosCommand', ''),
    customAndroidBuild: config.get<string>('build.androidCommand', ''),
    customFingerprint: config.get<string>('build.fingerprintCommand', ''),
    metroEnv: config.get<Record<string, string>>('metro.env', {}),
    autoAttachDebugger: config.get<boolean>('debugger.autoAttach', true),
    showTouchesInRecordings: config.get<boolean>('recording.showTouches', true),
    shortenStillParts: config.get<boolean>('recording.shortenStillParts', false),
    nodePath: config.get<string>('node.path', ''),
  };
}
