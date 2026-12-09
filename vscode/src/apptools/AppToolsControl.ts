// The App tab's commands (docs/vscode/understand/app-tab.md). Refresh reads the app's list again in the tab. Run App
// Command and Read App Panel work without the tab: a QuickPick of what the app registered, one input or QuickPick per
// argument, then the tab is shown and runs it, so the result lands where the form is.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { AppArgInfo, AppToolsList } from '../protocol/generated';
import { argError, type AppToolsAction, initialText, NOT_CONNECTED, NOTHING_REGISTERED } from './args';


export class AppToolsControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    private readonly post: (action: AppToolsAction) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.refreshAppTools', () => {
        this.showTool('App');
        this.post({ action: 'refresh' });
      }),
      vscode.commands.registerCommand('dockside.runAppCommand', () => this.runCommand()),
      vscode.commands.registerCommand('dockside.readAppPanel', () => this.readPanel()),
    );
  }

  private async list(): Promise<AppToolsList | undefined> {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showWarningMessage('The Dockside daemon is not running.');
      return undefined;
    }
    const r = await client.state.connection.request('appTools.list', {}).catch((e: Error) => ({ error: e.message }) as AppToolsList);
    if (r.error) {
      void vscode.window.showWarningMessage(r.error === NOT_CONNECTED ? `${NOT_CONNECTED}.` : r.error);
      return undefined;
    }
    return r;
  }

  private async runCommand(): Promise<void> {
    const commands = (await this.list())?.commands;
    if (!commands) return;
    if (!commands.length) return void vscode.window.showInformationMessage(`${NOTHING_REGISTERED}: the app registered no command().`);
    const picked = await vscode.window.showQuickPick(
      commands.map((c) => ({ label: c.name, detail: c.description || undefined, command: c })),
      { title: 'Run App Command', placeHolder: 'A command the app registered', matchOnDetail: true },
    );
    if (!picked) return;
    const args: Record<string, string> = {};
    const all = picked.command.args ?? [];
    for (const [i, arg] of all.entries()) {
      const text = await askArg(arg, `${picked.command.name} (${i + 1}/${all.length})`);
      if (text === undefined) return;
      args[arg.name] = text;
    }
    this.showTool('App');
    this.post({ action: 'run', name: picked.command.name, args });
  }

  private async readPanel(): Promise<void> {
    const panels = (await this.list())?.panels;
    if (!panels) return;
    if (!panels.length) return void vscode.window.showInformationMessage(`${NOTHING_REGISTERED}: the app registered no panel().`);
    const picked = await vscode.window.showQuickPick(
      panels.map((p) => ({ label: p.name, detail: p.description || undefined })),
      { title: 'Read App Panel', placeHolder: 'Data the app registered', matchOnDetail: true },
    );
    if (!picked) return;
    this.showTool('App');
    this.post({ action: 'read', name: picked.label });
  }

  dispose(): void {
    for (const d of this.disposables) d.dispose();
  }
}

/** One argument: a QuickPick for a boolean or a choice list, an input box otherwise. Undefined when cancelled. */
async function askArg(arg: AppArgInfo, title: string): Promise<string | undefined> {
  const start = initialText(arg);
  const choices = arg.type === 'boolean' ? ['true', 'false'] : arg.choices ?? [];
  if (choices.length) {
    const items = choices.map((c) => ({ label: c, description: c === start ? 'default' : undefined }));
    items.sort((a, b) => Number(b.label === start) - Number(a.label === start));
    return (await vscode.window.showQuickPick(items, { title, placeHolder: arg.description || arg.name }))?.label;
  }
  return vscode.window.showInputBox({
    title,
    prompt: `${arg.name} (${arg.type})${arg.description ? `: ${arg.description}` : ''}`,
    value: start,
    validateInput: (t) => argError(arg, t),
  });
}
