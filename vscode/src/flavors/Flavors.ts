// Build flavours (docs/vscode/run-debug/flavours.md): the status item, the picker, the remembered choice, and the
// files whose changes make the daemon read the flavours again.
import * as vscode from 'vscode';
import type { RpcConnection } from '../rpc/connection';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { FlavorItem, FlavorState } from '../protocol/generated';

/** [FlavorState] with its defaults filled in. */
type Shown = FlavorState & { flavors: FlavorItem[]; sources: string[] };

const shown = (s: FlavorState): Shown => ({ ...s, flavors: s.flavors ?? [], sources: s.sources ?? [] });

/**
 * workspaceState key where versions before the daemon remembered the flavour kept it. Still sent in `daemon.hello`:
 * the daemon takes it over while it has no choice of its own for the project. Nothing writes it any more.
 */
export const FLAVOR_KEY = 'dockside.flavor';

/** The files a flavour is read from, relative to the app root. */
const SOURCES = '{package.json,app.config.*,eas.json,.env.*,fastlane/.env.*}';

export class FlavorPicker implements vscode.Disposable {
  private readonly item = vscode.window.createStatusBarItem('dockside.flavor', vscode.StatusBarAlignment.Left, 49.5);
  private readonly disposables: vscode.Disposable[] = [];
  private state: Shown = { flavors: [], sources: [] };
  private refreshTimer: ReturnType<typeof setTimeout> | undefined;

  constructor(
    private readonly memento: vscode.Memento,
    private readonly daemon: () => DaemonClient | undefined,
    appRoot: string | undefined,
  ) {
    this.item.name = 'Dockside Flavour';
    this.item.command = 'dockside.selectFlavor';
    this.disposables.push(this.item, vscode.commands.registerCommand('dockside.selectFlavor', () => this.pick()));
    if (appRoot) {
      const watcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(vscode.Uri.file(appRoot), SOURCES));
      const changed = () => this.scheduleRefresh();
      this.disposables.push(watcher, watcher.onDidChange(changed), watcher.onDidCreate(changed), watcher.onDidDelete(changed));
    }
    this.render();
  }

  /** The flavour an older version saved, to send in `daemon.hello`. */
  get saved(): string | undefined {
    return this.memento.get<string>(FLAVOR_KEY);
  }

  bind(connection: RpcConnection): vscode.Disposable {
    return connection.on('flavor/changed', (state) => this.update(state));
  }

  daemonChanged(running: boolean): void {
    if (!running) this.update({ flavors: [], sources: [] });
    else void this.connection()?.request('flavor.list', {}).then((s) => this.update(s), () => undefined);
  }

  private update(state: FlavorState): Shown {
    this.state = shown(state);
    this.render();
    return this.state;
  }

  private render(): void {
    const { flavors, selected, variable, sources } = this.state;
    void vscode.commands.executeCommand('setContext', 'dockside.hasFlavors', flavors.length > 0);
    if (!flavors.length) {
      this.item.hide();
      return;
    }
    const env = flavors.find((f) => f.name === selected)?.env ?? {};
    this.item.text = `$(layers) ${selected ?? 'Flavour'}`;
    this.item.tooltip = `Flavour ${selected ?? '(none)'}${Object.keys(env).length ? ` (${envText(env)})` : ''}\n` +
      `${variable ? `Variable ${variable}` : 'eas.json build profiles'}, found in ${sources.join(', ')}.\nClick to choose another.`;
    this.item.show();
  }

  private connection(): RpcConnection | undefined {
    const d = this.daemon();
    return d?.state.kind === 'running' ? d.connection : undefined;
  }

  /** Files changed: the daemon reads the flavours again, and `flavor/changed` follows if they differ. */
  private scheduleRefresh(): void {
    clearTimeout(this.refreshTimer);
    this.refreshTimer = setTimeout(() => void this.connection()?.request('flavor.list', { refresh: true }).catch(() => undefined), 300);
  }

  private async pick(): Promise<void> {
    const connection = this.connection();
    if (!connection) {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return;
    }
    const state = this.update(await connection.request('flavor.list', { refresh: true }));
    if (!state.flavors.length) {
      void vscode.window.showInformationMessage('This app has no flavours: Run App uses its config as it is.');
      return;
    }
    const chosen = await vscode.window.showQuickPick(
      state.flavors.map((f) => ({
        label: f.name,
        description: [envText(f.env), f.name === state.default ? 'default' : undefined].filter(Boolean).join(' · '),
        detail: state.sources.join(', '),
        picked: f.name === state.selected,
        iconPath: f.name === state.selected ? new vscode.ThemeIcon('check') : undefined,
      })),
      { placeHolder: `Flavour for Run App (now ${state.selected ?? 'none'})` },
    );
    if (!chosen || chosen.label === state.selected) return;
    this.update(await connection.request('flavor.select', { name: chosen.label }));
    const run = await vscode.window.showInformationMessage(
      `Flavour ${chosen.label}: Run App builds and starts it (the bundler restarts with it).`, 'Run App');
    if (run) await vscode.commands.executeCommand('dockside.run');
  }

  dispose(): void {
    clearTimeout(this.refreshTimer);
    this.disposables.forEach((d) => d.dispose());
  }
}

function envText(env: Record<string, string>): string {
  return Object.entries(env).map(([k, v]) => `${k}=${v}`).join(' ');
}
