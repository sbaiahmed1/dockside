// The device's commands for the palette and keybindings: the same actions as the device toolbar of the panel
// (docs/vscode/run-debug/device.md, "VS Code surface").
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { Button } from '../protocol/generated';
import type { RpcConnection as Connection } from '../rpc/connection';
import { mirrorCandidates } from './rules';

const BUTTONS: Record<string, Button> = {
  'dockside.pressHome': 'home',
  'dockside.pressBack': 'back',
  'dockside.pressAppSwitch': 'appSwitch',
  'dockside.pressLock': 'lock',
  'dockside.volumeUp': 'volumeUp',
  'dockside.volumeDown': 'volumeDown',
};

export function registerDeviceCommands(daemon: () => DaemonClient | undefined): vscode.Disposable {
  /** Runs [action] on the daemon's connection, and shows why it failed. */
  const withDaemon = (action: (c: Connection) => Promise<unknown>) => async () => {
    const client = daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return;
    }
    try {
      await action(client.state.connection);
    } catch (e) {
      void vscode.window.showWarningMessage((e as Error).message);
    }
  };
  return vscode.Disposable.from(
    ...Object.entries(BUTTONS).map(([command, button]) =>
      vscode.commands.registerCommand(command, withDaemon((c) => c.request('device.button', { button })))),
    vscode.commands.registerCommand('dockside.rotateDevice', withDaemon((c) => c.request('device.rotate', { turns: 1 }))),
    vscode.commands.registerCommand('dockside.foldDevice', withDaemon(fold)),
    vscode.commands.registerCommand('dockside.refreshDevices', withDaemon((c) => c.request('device.refresh', {}))),
    vscode.commands.registerCommand('dockside.startDevice', withDaemon(async (c) => {
      const { selected } = await c.request('device.getState', {});
      if (!selected) return vscode.commands.executeCommand('dockside.selectDevice');
      return c.request('device.select', { id: selected.id });
    })),
    vscode.commands.registerCommand('dockside.mirrorToDevice', withDaemon((c) => mirrorTo(c))),
    vscode.commands.registerCommand('dockside.stopMirror', withDaemon((c) => c.request('device.stopMirror', {}))),
  );
}

async function fold(c: Connection): Promise<void> {
  const { session } = await c.request('device.getState', {});
  if (session?.unfolded === undefined || session.unfolded === null) {
    void vscode.window.showInformationMessage('Only a foldable iPhone simulator (iPhone Duo) folds. Select one first.');
    return;
  }
  const chosen = await vscode.window.showQuickPick(
    [{ label: 'Closed', angle: 0 }, { label: 'Half Open', angle: 90 }, { label: 'Open', angle: 180 }],
    { title: `Fold ${session.device.name}`, placeHolder: session.unfolded ? 'It shows its inner screen' : 'It shows its outer screen' },
  );
  if (chosen) await c.request('device.fold', { angle: chosen.angle, device: session.device.id });
}

async function mirrorTo(c: Connection): Promise<void> {
  const { selected } = await c.request('device.getState', {});
  if (!selected) {
    void vscode.window.showInformationMessage('Select a device first.');
    return;
  }
  const others = mirrorCandidates((await c.request('device.refresh', {})).devices, selected);
  if (!others.length) {
    void vscode.window.showInformationMessage('No other device to mirror to.');
    return;
  }
  const chosen = await vscode.window.showQuickPick(
    others.map((d) => ({
      label: d.name,
      description: d.osVersion,
      detail: d.running ? undefined : 'Boots when chosen',
      device: d,
    })),
    { title: 'Mirror To', placeHolder: `Show a second device next to ${selected.name}, with taps and typing sent to both` },
  );
  if (!chosen) return;
  await vscode.window.withProgress(
    { location: vscode.ProgressLocation.Notification, title: `Starting ${chosen.device.name}…` },
    () => c.request('device.startMirror', { id: chosen.device.id }),
  );
}
