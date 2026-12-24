// The device item in the status bar, and the context keys that follow the daemon and the device
// (docs/vscode/foundations/extension-shell.md, "Status bar", "Context keys").
import * as vscode from 'vscode';
import type { DaemonState } from './daemon/DaemonClient';
import type { Device, DeviceState, Session } from './protocol/generated';

export class DeviceStatus implements vscode.Disposable {
  private readonly item = vscode.window.createStatusBarItem('dockside.device', vscode.StatusBarAlignment.Left, 50);
  private selected?: Device;
  private session?: Session;
  private activity?: string;
  private daemon: DaemonState['kind'] = 'stopped';

  constructor() {
    this.item.name = 'Dockside Device';
    this.item.command = 'dockside.showDevice';
    this.render();
  }

  daemonChanged(state: DaemonState): void {
    this.daemon = state.kind;
    if (state.kind !== 'running') {
      this.selected = undefined;
      this.session = undefined;
      this.activity = undefined;
    }
    void vscode.commands.executeCommand('setContext', 'dockside.daemonRunning', state.kind === 'running');
    this.render();
  }

  update(state: Partial<DeviceState>): void {
    if ('selected' in state) this.selected = state.selected;
    if ('session' in state) this.session = state.session;
    if ('activity' in state) this.activity = state.activity;
    void vscode.commands.executeCommand('setContext', 'dockside.hasDevice', !!this.selected);
    void vscode.commands.executeCommand('setContext', 'dockside.platform', this.selected?.platform ?? '');
    void vscode.commands.executeCommand('setContext', 'dockside.deviceRunning', !!this.selected?.running);
    void vscode.commands.executeCommand('setContext', 'dockside.deviceFolds', typeof this.session?.unfolded === 'boolean');
    if ('mirror' in state) void vscode.commands.executeCommand('setContext', 'dockside.mirroring', !!state.mirror);
    this.render();
  }

  private render(): void {
    if (this.daemon === 'stopped') {
      this.item.hide();
      return;
    }
    if (this.daemon === 'starting') {
      this.item.text = '$(loading~spin) Dockside';
      this.item.tooltip = 'Starting Dockside…';
    } else if (this.daemon === 'failed') {
      this.item.text = '$(error) Dockside';
      this.item.tooltip = 'The Dockside daemon stopped. Click to show its log.';
      this.item.command = 'dockside.showDaemonLog';
    } else {
      this.item.command = 'dockside.showDevice';
      const busy = this.activity || this.session?.state === 'starting';
      const icon = busy ? '$(loading~spin)' : this.session?.state === 'failed' ? '$(warning)' : '$(device-mobile)';
      this.item.text = `${icon} ${this.selected?.name ?? 'No device'}`;
      this.item.tooltip = this.activity ?? this.session?.message ?? (this.selected ? `${this.selected.name} (${this.selected.osVersion}). Click to show Dockside.` : 'No device chosen. Click to show Dockside.');
    }
    this.item.show();
  }

  dispose(): void {
    this.item.dispose();
  }
}
