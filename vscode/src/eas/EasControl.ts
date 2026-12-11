// The Ship → EAS tab's commands and state (docs/vscode/ship/eas.md; the plugin's EasPanel). Every call runs the EAS
// CLI, which can take longer than the page's request timeout (the first `npx eas-cli` downloads it), so the page sends
// its actions through these commands and gets the state back as `view/eas`. Start Build and Publish Update show a
// cancellable notification; cancelling stops the CLI.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { EasBuild, EasUpdate } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import {
  type EasState, initialState, NOT_LOGGED_IN, PLATFORMS, profileChoices, publishedLine, startedLine, summaryOf,
} from './eas';

const ANOTHER = 'Type another profile…';

export class EasControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private state: EasState = initialState();

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (state: EasState) => void,
    private readonly appRoot: () => string | undefined,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.easRefresh', () => this.refresh()),
      vscode.commands.registerCommand('dockside.easStartBuild', (platform?: string, profile?: string) => this.startBuild(platform, profile)),
      vscode.commands.registerCommand('dockside.easPublishUpdate', (branch?: string, message?: string) => this.publishUpdate(branch, message)),
      vscode.commands.registerCommand('dockside.easOpenBuild', (artifact?: string) => this.openBuild(artifact)),
      vscode.commands.registerCommand('dockside.easLogin', () => this.login()),
    );
  }

  /** The page asks for the state when it opens (`view.eas`). */
  current(): EasState {
    return this.state;
  }

  private change(change: Partial<EasState>): void {
    this.state = { ...this.state, ...change };
    this.post(this.state);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    return client.state.connection;
  }

  /** Reads the account, then the builds and updates, as the plugin's Refresh. */
  async refresh(): Promise<EasState> {
    const c = this.connection();
    if (!c || this.state.busy) return this.state;
    this.showTool('EAS');
    this.change({ busy: 'Reading from EAS (the first run downloads the EAS CLI)…' });
    try {
      const { account } = await c.request('eas.whoami', {});
      // No return in here: the state returned is the one after `finally` (busy cleared).
      if (!account) {
        this.change({ account: null, notLoggedIn: true, status: NOT_LOGGED_IN, builds: [], updates: [] });
      } else {
        const [b, u] = await Promise.all([c.request('eas.builds', {}), c.request('eas.updates', {})]);
        const builds = b.ok ? b.builds ?? [] : [];
        const updates = u.ok ? u.updates ?? [] : [];
        const status = !b.ok ? b.message ?? 'The builds could not be read.'
          : !u.ok && !builds.length ? u.message ?? 'The updates could not be read.'
            : summaryOf(account, builds.length, updates.length);
        this.change({ account, notLoggedIn: false, status, builds, updates });
      }
    } catch (e) {
      this.change({ status: (e as Error).message });
    } finally {
      this.change({ busy: undefined });
    }
    return this.state;
  }

  /** Platform, then profile (eas.json's, or the usual three, or typed), then the build starts without waiting for it. */
  async startBuild(platform?: string, profile?: string): Promise<EasBuild[] | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    platform ??= await vscode.window.showQuickPick([...PLATFORMS], { title: 'Start EAS Build', placeHolder: 'Platform' });
    if (!platform) return undefined;
    if (!profile) {
      const { profiles } = await c.request('eas.profiles', {});
      const picked = await vscode.window.showQuickPick([...profileChoices(profiles), ANOTHER], { title: 'Start EAS Build', placeHolder: 'Build profile (eas.json)' });
      profile = picked === ANOTHER
        ? await vscode.window.showInputBox({ title: 'Start EAS Build', prompt: 'Build profile (eas.json)', validateInput: (v) => (v.trim() ? undefined : 'Type a profile name.') })
        : picked;
    }
    if (!profile) return undefined;
    this.showTool('EAS');
    const title = `Starting the ${platform} build (${profile})…`;
    const r = await this.long(title, (token) => c.request('eas.startBuild', { platform: platform!, profile: profile! }, token));
    if (!r) return undefined;
    if (!r.ok) {
      this.change({ status: r.message ?? 'The build did not start.' });
      return undefined;
    }
    const builds = r.builds ?? [];
    void vscode.window.showInformationMessage(startedLine(builds));
    await this.refresh();
    this.change({ status: startedLine(builds) });
    return builds;
  }

  /** Branch (default "preview"), then message, then the update is published (it builds the bundle first). */
  async publishUpdate(branch?: string, message?: string): Promise<EasUpdate[] | undefined> {
    const c = this.connection();
    if (!c) return undefined;
    branch ??= await vscode.window.showInputBox({ title: 'Publish EAS Update', prompt: 'Branch', value: 'preview', validateInput: (v) => (v.trim() ? undefined : 'Name the branch.') });
    if (!branch) return undefined;
    message ??= await vscode.window.showInputBox({ title: 'Publish EAS Update', prompt: 'Message' });
    if (message === undefined) return undefined;
    this.showTool('EAS');
    const r = await this.long(`Publishing to ${branch}…`, (token) => c.request('eas.publishUpdate', { branch: branch!, message: message! }, token));
    if (!r) return undefined;
    if (!r.ok) {
      this.change({ status: r.message ?? 'The update was not published.' });
      return undefined;
    }
    const updates = r.updates ?? [];
    void vscode.window.showInformationMessage(publishedLine(updates.length, branch));
    await this.refresh();
    this.change({ status: publishedLine(updates.length, branch) });
    return updates;
  }

  /** A long CLI call in a cancellable notification; undefined when cancelled or when it failed (said in the tab). */
  private async long<R>(title: string, call: (token: vscode.CancellationToken) => Promise<R>): Promise<R | undefined> {
    this.change({ busy: title });
    try {
      return await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title, cancellable: true }, (_progress, token) => call(token));
    } catch (e) {
      this.change({ status: /cancel/i.test((e as Error).message) ? 'Cancelled.' : (e as Error).message });
      return undefined;
    } finally {
      this.change({ busy: undefined });
    }
  }

  /** Downloads a finished build: its artifact URL opens in the browser. */
  async openBuild(artifact?: string): Promise<boolean> {
    if (!artifact || !/^https?:\/\//.test(artifact)) return false;
    return vscode.env.openExternal(vscode.Uri.parse(artifact));
  }

  /** A terminal in the app's folder running `npx eas-cli login` (it asks for the account interactively). */
  login(): vscode.Terminal {
    const terminal = vscode.window.createTerminal({ name: 'EAS login', cwd: this.appRoot() });
    terminal.show();
    terminal.sendText('npx eas-cli login');
    return terminal;
  }

  dispose(): void {
    for (const d of this.disposables) d.dispose();
  }
}
