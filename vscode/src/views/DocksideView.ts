// One webview view of the Dockside container: it renders the page, forwards the webview's requests to the daemon,
// and its subscribed events back (docs/vscode/foundations/webview-ui.md, "Message bus").
import * as vscode from 'vscode';
import type { DaemonClient, DaemonState } from '../daemon/DaemonClient';
import { ErrorCodes, RpcError } from '../rpc/connection';
import type { ToExtension, ToWebview, ViewConfig, ViewName } from '../webview-messages';
import { page } from './page';

export interface Blocker {
  /** Why views cannot work, or undefined when they can. */
  reason(): string | undefined;
  readonly onDidChange: vscode.Event<void>;
}

export class DocksideView implements vscode.WebviewViewProvider, vscode.Disposable {
  private view?: vscode.WebviewView;
  private readonly subscribed = new Set<string>();
  private readonly disposables: vscode.Disposable[] = [];
  private connectionListener?: vscode.Disposable;

  constructor(
    private readonly name: ViewName,
    private readonly extensionUri: vscode.Uri,
    private readonly daemon: () => DaemonClient | undefined,
    private readonly blocker: Blocker,
    onDaemonChange: vscode.Event<DaemonState>,
  ) {
    this.disposables.push(onDaemonChange(() => this.render()), blocker.onDidChange(() => this.render()));
  }

  get id(): string {
    return `dockside.${this.name}`;
  }

  get visible(): boolean {
    return this.view?.visible ?? false;
  }

  resolveWebviewView(view: vscode.WebviewView): void {
    this.view = view;
    view.webview.options = { enableScripts: true, localResourceRoots: [vscode.Uri.joinPath(this.extensionUri, 'media')] };
    this.disposables.push(
      view.webview.onDidReceiveMessage((m: ToExtension) => this.receive(m)),
      view.onDidDispose(() => {
        this.view = undefined;
        this.unsubscribeAll();
      }),
    );
    this.render();
  }

  /** Sends a message to the page (dropped when the view is not resolved). */
  post(message: ToWebview): void {
    void this.view?.webview.postMessage(message);
  }

  async reveal(): Promise<void> {
    await vscode.commands.executeCommand(`${this.id}.focus`);
  }

  private config(): ViewConfig {
    const blocked = this.blocker.reason();
    const state = this.daemon()?.state;
    if (blocked) return { view: this.name, blocked };
    if (!state || state.kind === 'stopped') return { view: this.name, blocked: 'The Dockside daemon is not running.' };
    if (state.kind === 'starting') return { view: this.name, blocked: 'Starting Dockside…' };
    if (state.kind === 'failed') return { view: this.name, blocked: state.message };
    return { view: this.name, frames: state.hello.frames };
  }

  /** Rebuilds the page: the frame socket's port is part of its CSP, so a new daemon needs a new page. */
  private render(): void {
    if (!this.view) return;
    this.unsubscribeAll();
    this.connectionListener?.dispose();
    this.connectionListener = undefined;
    const state = this.daemon()?.state;
    if (state?.kind === 'running') {
      this.connectionListener = state.connection.onAny((event, payload) => {
        if (this.subscribed.has(event)) this.post({ type: 'event', event, payload });
      });
    }
    this.view.webview.html = page(this.view.webview, this.extensionUri, this.config());
  }

  private async receive(message: ToExtension): Promise<void> {
    switch (message.type) {
      case 'request': {
        try {
          const result = await this.forward(message.method, message.params);
          this.post({ type: 'response', id: message.id, result });
        } catch (e) {
          const error = e instanceof RpcError ? { code: e.code, message: e.message } : { code: ErrorCodes.internalError, message: String((e as Error)?.message ?? e) };
          this.post({ type: 'response', id: message.id, error });
        }
        return;
      }
      case 'subscribe':
        return this.changeSubscriptions(message.events, true);
      case 'unsubscribe':
        return this.changeSubscriptions(message.events, false);
      case 'command':
        await vscode.commands.executeCommand(message.command, ...(message.args ?? []));
        return;
    }
  }

  private forward(method: string, params: unknown): Promise<unknown> {
    const client = this.daemon();
    if (!client) return Promise.reject(new RpcError(ErrorCodes.internalError, 'The Dockside daemon is not running.'));
    const request = client.connection.requestRaw(method, params);
    let timer: NodeJS.Timeout | undefined;
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new RpcError(ErrorCodes.timedOut, `${method} got no answer in 30 s`)), 30_000);
    });
    return Promise.race([request, timeout]).finally(() => clearTimeout(timer));
  }

  /** Gated events (logs, network…) are started in the daemon only while a view wants them. */
  private changeSubscriptions(events: string[], on: boolean): void {
    const changed = events.filter((e) => this.subscribed.has(e) !== on);
    for (const e of changed) on ? this.subscribed.add(e) : this.subscribed.delete(e);
    const client = this.daemon();
    if (!changed.length || client?.state.kind !== 'running') return;
    void client.connection.request(on ? 'events.subscribe' : 'events.unsubscribe', { topics: changed }).catch(() => undefined);
  }

  private unsubscribeAll(): void {
    if (this.subscribed.size) this.changeSubscriptions([...this.subscribed], false);
    this.subscribed.clear();
  }

  dispose(): void {
    this.connectionListener?.dispose();
    for (const d of this.disposables) d.dispose();
  }
}
