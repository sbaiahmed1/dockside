// The State tab's commands (docs/vscode/understand/state.md): Refresh, Follow the App, Jump to This State, Refetch and
// Invalidate Query, Expand / Collapse All, and Copy Value / Copy Path in the tree. The tab knows the store and entry
// chosen: a command run from the palette asks it, and it runs the command again with them. The context menus give
// them straight away (the row's data-vscode-context).
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { RpcConnection } from '../rpc/connection';

export const STATE_FOLLOWING_CONTEXT = 'dockside.stateFollowing';

/** A command's target: a store, and an entry of its log. */
interface Target {
  id?: unknown;
  seq?: unknown;
  canJump?: unknown;
}

export class StateControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private following = true;
  private lastKey = '';

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly showTool: (tab: string) => void,
    /** Tells the tab: refresh, follow, jump, refetch, invalidate, expandAll, collapseAll. */
    private readonly post: (action: string, on?: boolean) => void,
  ) {
    void vscode.commands.executeCommand('setContext', STATE_FOLLOWING_CONTEXT, true);
    this.disposables.push(
      vscode.commands.registerCommand('dockside.refreshState', () => {
        this.showTool('State');
        this.post('refresh');
      }),
      vscode.commands.registerCommand('dockside.followState', (on?: unknown) => this.follow(typeof on === 'boolean' ? on : !this.following)),
      vscode.commands.registerCommand('dockside.jumpToState', (t?: Target) => this.jump(t)),
      vscode.commands.registerCommand('dockside.refetchQuery', (t?: Target) => this.query('refetch', t)),
      vscode.commands.registerCommand('dockside.invalidateQuery', (t?: Target) => this.query('invalidate', t)),
      vscode.commands.registerCommand('dockside.stateExpandAll', () => this.post('expandAll')),
      vscode.commands.registerCommand('dockside.stateCollapseAll', () => this.post('collapseAll')),
      vscode.commands.registerCommand('dockside.stateCopyValue', (t?: { value?: unknown }) => this.copy(t?.value)),
      vscode.commands.registerCommand('dockside.stateCopyPath', (t?: { path?: unknown }) => this.copy(t?.path)),
    );
  }

  get isFollowing(): boolean {
    return this.following;
  }

  private follow(on: boolean): void {
    this.following = on;
    void vscode.commands.executeCommand('setContext', STATE_FOLLOWING_CONTEXT, on);
    this.post('follow', on);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    if (client?.state.kind === 'running') return client.state.connection;
    void vscode.window.showWarningMessage('The Dockside daemon is not running.');
    return undefined;
  }

  private async jump(t: Target | undefined): Promise<void> {
    if (typeof t?.id !== 'string' || typeof t.seq !== 'number') {
      this.showTool('State');
      this.post('jump');
      return;
    }
    const c = this.connection();
    if (!c) return;
    const r = await c.request('state.jump', { id: t.id, seq: t.seq }).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!r.ok) void vscode.window.showWarningMessage(r.error ?? 'The app did not jump to this state.');
    this.post('refresh');
  }

  private async query(action: 'refetch' | 'invalidate', t: Target | undefined): Promise<void> {
    if (typeof t?.id !== 'string') {
      this.showTool('State');
      this.post(action);
      return;
    }
    const key = await vscode.window.showInputBox({
      title: action === 'refetch' ? 'Refetch Query' : 'Invalidate Query',
      prompt: 'Query key (JSON, e.g. ["profile"])',
      value: this.lastKey,
      validateInput: (v) => {
        try {
          JSON.parse(v);
          return undefined;
        } catch {
          return 'Not JSON, e.g. ["profile"]';
        }
      },
    });
    if (key === undefined) return;
    this.lastKey = key;
    const c = this.connection();
    if (!c) return;
    const r = await c.request('state.query', { id: t.id, action, key }).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!r.ok) void vscode.window.showWarningMessage(r.error ?? 'The query was not found.');
    else this.post('refresh');
  }

  private async copy(text: unknown): Promise<void> {
    if (typeof text !== 'string') return;
    await vscode.env.clipboard.writeText(text);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
