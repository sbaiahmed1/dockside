// The network lab outside the panel (docs/vscode/run-debug/network.md, "VS Code surface"): a status bar warning while
// throttling, loss or rules change the app's traffic, the commands, and a notification for a request held at a
// breakpoint while the panel is not in front.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { NetworkLab, NetworkProfile } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { labSummary } from './rules';

const PROFILES: { profile: NetworkProfile; label: string; detail: string }[] = [
  { profile: 'none', label: 'No throttling', detail: '' },
  { profile: 'fast4g', label: 'Fast 4G', detail: '40 ms, 9 Mbit/s' },
  { profile: '4g', label: '4G', detail: '100 ms, 4 Mbit/s' },
  { profile: '3g', label: '3G', detail: '300 ms, 750 kbit/s' },
  { profile: 'slow3g', label: 'Slow 3G', detail: '400 ms, 400 kbit/s' },
  { profile: 'edge', label: 'EDGE', detail: '840 ms, 240 kbit/s' },
  { profile: 'offline', label: 'Offline', detail: 'every request fails' },
];

export class NetworkControl implements vscode.Disposable {
  private readonly item = vscode.window.createStatusBarItem('dockside.network', vscode.StatusBarAlignment.Left, 48);
  private lab?: NetworkLab;
  /** Held requests already announced. */
  private readonly announced = new Set<number>();
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly panelInFront: () => boolean,
    showTool: (tab: string) => void,
  ) {
    this.item.name = 'Dockside Network Conditions';
    this.item.command = 'dockside.setNetworkProfile';
    this.disposables.push(
      vscode.commands.registerCommand('dockside.showNetwork', () => showTool('Network')),
      vscode.commands.registerCommand('dockside.clearNetwork', () => this.connection()?.request('network.clear', {})),
      vscode.commands.registerCommand('dockside.setNetworkProfile', () => this.pickProfile()),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('network.getLab', {}).then((lab) => this.update(lab), () => undefined);
    return connection.on('network/lab', (lab) => this.update(lab));
  }

  daemonChanged(running: boolean): void {
    if (running) return;
    this.lab = undefined;
    this.announced.clear();
    this.render();
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  private update(lab: NetworkLab): void {
    this.lab = lab;
    this.render();
    const held = new Set(lab.held.map((h) => h.id));
    for (const id of [...this.announced]) if (!held.has(id)) this.announced.delete(id);
    for (const h of lab.held) {
      if (this.announced.has(h.id)) continue;
      this.announced.add(h.id);
      if (!this.panelInFront()) void this.announce(h.id, `${h.method} ${h.url}`);
    }
  }

  private async announce(id: number, what: string): Promise<void> {
    const choice = await vscode.window.showInformationMessage(`Held at a breakpoint: ${what}`, 'Continue', 'Fail');
    if (!choice) return;
    await this.connection()?.request('network.release', { id, proceed: choice === 'Continue' }).catch(() => undefined);
  }

  private render(): void {
    const summary = this.lab && labSummary(this.lab);
    if (!summary) {
      this.item.hide();
      return;
    }
    this.item.text = `$(warning) ${summary}`;
    this.item.tooltip = 'Dockside changes the app’s network traffic. Click to choose the network conditions.';
    this.item.backgroundColor = new vscode.ThemeColor('statusBarItem.warningBackground');
    this.item.show();
  }

  private async pickProfile(): Promise<void> {
    const connection = this.connection();
    if (!connection) {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return;
    }
    const current = this.lab?.profile ?? 'none';
    const chosen = await vscode.window.showQuickPick(
      PROFILES.map((p) => ({ ...p, description: p.profile === current ? `${p.detail}${p.detail ? ' · ' : ''}current` : p.detail })),
      { title: 'Network Conditions', placeHolder: 'For the app’s fetch and XMLHttpRequest requests' },
    );
    if (chosen) await connection.request('network.setProfile', { profile: chosen.profile });
  }

  dispose(): void {
    this.item.dispose();
    this.disposables.forEach((d) => d.dispose());
  }
}
