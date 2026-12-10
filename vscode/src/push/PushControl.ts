// Ship → Push & Links in VS Code (docs/vscode/ship/push-and-links.md; the plugin's PushPanel): sending a notification
// or opening a link, with the modal confirmations the page cannot show (allow notifications and send again, delete a
// preset), and the Command Palette's Send Push and Open Deep Link.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { PushPreset } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { dataProblem, sentStatus } from './push';

export const TAB = 'Push & Links';

export class PushControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    /** Shows a status line in the tab (a send started from the Command Palette). */
    private readonly status: (text: string) => void,
  ) {
    this.disposables = [
      vscode.commands.registerCommand('dockside.sendPush', (name?: string) => this.sendPreset(name)),
      vscode.commands.registerCommand('dockside.openDeepLink', (url?: string) => this.openDeepLink(url)),
    ];
  }

  private connection(): RpcConnection {
    const client = this.daemon();
    if (client?.state.kind !== 'running') throw new Error('The Dockside daemon is not running.');
    return client.state.connection;
  }

  /** Sends [p] (a notification or a link) and returns the status line. */
  async send(p: PushPreset): Promise<string> {
    const c = this.connection();
    if (p.kind === 'link') {
      const url = (p.url ?? '').trim();
      if (!url) return 'Type a link.';
      try {
        await c.request('push.openLink', { url });
        return `Opened ${url}`;
      } catch (e) {
        return `Could not open ${url}: ${(e as Error).message}`;
      }
    }
    const data = p.data ?? '{}';
    const problem = dataProblem(data);
    if (problem) return `Not sent: ${problem}`;
    const params = { title: p.title ?? '', body: p.body ?? '', data };
    let sent = await c.request('push.send', params);
    if (sent.notAllowed && (await this.askToAllow())) {
      this.status('Allowing notifications: the simulator restarts…');
      try {
        await c.request('deviceSettings.setPermission', { permission: 'NOTIFICATIONS', action: 'GRANT' });
        sent = await c.request('push.send', params);
      } catch (e) {
        return `Not sent: Could not allow notifications: ${(e as Error).message}`;
      }
    }
    return sentStatus(sent);
  }

  private async askToAllow(): Promise<boolean> {
    const answer = await vscode.window.showWarningMessage(
      'The app is not allowed to show notifications on this simulator, so iOS refused the push.',
      { modal: true, detail: 'Allow notifications and send again? The simulator restarts to apply it (about 30 seconds), and the app is launched again.' },
      'Allow and Send',
    );
    return answer === 'Allow and Send';
  }

  async confirmDelete(name: string): Promise<boolean> {
    return (await vscode.window.showWarningMessage(`Delete ${name}?`, { modal: true }, 'Delete')) === 'Delete';
  }

  /** A preset by name (a quick pick without one); shows the tab with the result. */
  private async sendPreset(name?: string): Promise<void> {
    let presets: PushPreset[];
    try {
      presets = (await this.connection().request('push.presets', {})).presets;
    } catch (e) {
      void vscode.window.showErrorMessage((e as Error).message);
      return;
    }
    const preset = name !== undefined
      ? presets.find((p) => p.name === name)
      : (await vscode.window.showQuickPick(presets.map((p) => ({ label: `$(${p.kind === 'link' ? 'link' : 'bell'}) ${p.name}`, preset: p })), { placeHolder: 'Send a preset' }))?.preset;
    if (!preset) {
      if (name !== undefined) void vscode.window.showErrorMessage(`No preset named ${name}.`);
      return;
    }
    this.showTool(TAB);
    this.report(await this.send(preset));
  }

  private async openDeepLink(url?: string): Promise<void> {
    let link = url;
    if (link === undefined) {
      let scheme: string | undefined;
      try {
        scheme = (await this.connection().request('push.presets', {})).scheme;
      } catch (e) {
        void vscode.window.showErrorMessage((e as Error).message);
        return;
      }
      const prefix = scheme ? `${scheme}://` : '';
      link = await vscode.window.showInputBox({
        title: 'Open Deep Link',
        prompt: 'The link opens on the selected device.',
        value: prefix,
        valueSelection: [prefix.length, prefix.length],
        placeHolder: 'myapp://path',
        validateInput: (v) => (v.includes('://') ? undefined : 'Type a URL with its scheme, such as expoapp://explore.'),
      });
      if (!link) return;
    }
    this.report(await this.send({ name: link, kind: 'link', url: link }));
  }

  private report(text: string): void {
    this.status(text);
    if (text.startsWith('Sent') || text.startsWith('Opened')) void vscode.window.setStatusBarMessage(text, 5000);
    else void vscode.window.showWarningMessage(text);
  }

  dispose(): void {
    for (const d of this.disposables) d.dispose();
  }
}
