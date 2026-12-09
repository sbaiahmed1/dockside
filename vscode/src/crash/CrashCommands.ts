// The Crashes commands (docs/vscode/run-debug/crashes.md, "VS Code surface"). A new crash is announced by the daemon
// itself, as a notice with Show Crash (CrashService.announce), so nothing here listens for it.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { CrashSummary } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';

export function registerCrashCommands(daemon: () => DaemonClient | undefined, showTool: (tab: string) => void): vscode.Disposable[] {
  const connection = (): RpcConnection | undefined => {
    const client = daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  };
  return [
    vscode.commands.registerCommand('dockside.showCrashes', () => showTool('Crashes')),
    vscode.commands.registerCommand('dockside.refreshCrashes', async () => {
      showTool('Crashes');
      const c = connection();
      if (!c) return;
      const { crashes } = await c.request('crash.list', { refresh: true });
      vscode.window.setStatusBarMessage(crashes.length ? `Dockside: ${crashes.length} crash${crashes.length === 1 ? '' : 'es'} of the app on this device` : 'Dockside: no crash of the app on this device', 4000);
    }),
    vscode.commands.registerCommand('dockside.copyCrashReport', async () => {
      const c = connection();
      if (!c) return;
      const { crashes } = await c.request('crash.list', { refresh: true });
      if (!crashes.length) {
        void vscode.window.showInformationMessage('No crash of the app on this device.');
        return;
      }
      const picked = crashes.length === 1 ? crashes[0] : (await vscode.window.showQuickPick(crashes.map(item), { placeHolder: 'Crash report to copy' }))?.crash;
      if (!picked) return;
      const { raw } = await c.request('crash.report', { id: picked.id });
      await vscode.env.clipboard.writeText(raw);
      vscode.window.setStatusBarMessage(`Dockside: ${picked.title} report copied`, 4000);
    }),
  ];
}

function item(crash: CrashSummary): vscode.QuickPickItem & { crash: CrashSummary } {
  return { label: `$(error) ${crash.title}`, description: new Date(crash.time).toLocaleString(), detail: crash.reason ?? undefined, crash };
}
