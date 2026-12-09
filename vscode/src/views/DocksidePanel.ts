// The Dockside panel: one webview in the editor area, beside the code, laid out as the JetBrains tool window
// (the device on the left, the tools in groups of tabs on the right). It forwards the webview's requests to the
// daemon, its subscribed events back, and answers the few `view.*` requests the extension keeps
// (docs/vscode/foundations/webview-ui.md, "Message bus").
import * as vscode from 'vscode';
import type { DaemonClient, DaemonState } from '../daemon/DaemonClient';
import { ErrorCodes, RpcError } from '../rpc/connection';
import type { PanelVisible, ToExtension, ToWebview, ViewConfig } from '../webview-messages';
import { page } from './page';

export const PANEL_TYPE = 'dockside.panel';

export interface Blocker {
  /** Why the panel cannot work, or undefined when it can. */
  reason(): string | undefined;
  readonly onDidChange: vscode.Event<void>;
}

/** Requests the extension answers itself (the run's output it keeps). */
export type LocalRequests = Record<string, (params: unknown) => unknown | Promise<unknown>>;

export class DocksidePanel implements vscode.WebviewPanelSerializer, vscode.Disposable {
  private panel?: vscode.WebviewPanel;
  private readonly subscribed = new Set<string>();
  private readonly disposables: vscode.Disposable[] = [];
  private readonly panelDisposables: vscode.Disposable[] = [];
  private connectionListener?: vscode.Disposable;
  /** Messages for a page that is still loading: posted once it says it is ready. */
  private queue: ToWebview[] = [];
  private ready = false;

  constructor(
    private readonly extensionUri: vscode.Uri,
    private readonly daemon: () => DaemonClient | undefined,
    private readonly blocker: Blocker,
    onDaemonChange: vscode.Event<DaemonState>,
    private readonly local: LocalRequests,
  ) {
    this.disposables.push(onDaemonChange(() => this.render()), blocker.onDidChange(() => this.render()));
  }

  get isOpen(): boolean {
    return !!this.panel;
  }

  /** Open and in front in its editor group. */
  get visible(): boolean {
    return !!this.panel?.visible;
  }

  /** Opens the panel beside the editor, or shows it where it is. */
  show(preserveFocus = false): void {
    if (this.panel) {
      this.panel.reveal(undefined, preserveFocus);
      return;
    }
    const panel = vscode.window.createWebviewPanel(PANEL_TYPE, 'Dockside', { viewColumn: vscode.ViewColumn.Beside, preserveFocus }, this.options());
    this.attach(panel);
  }

  /** VS Code reopening the panel after a reload. */
  async deserializeWebviewPanel(panel: vscode.WebviewPanel): Promise<void> {
    panel.webview.options = this.options();
    this.attach(panel);
  }

  /** Sends a message to the page; kept until it is ready. */
  post(message: ToWebview): void {
    if (!this.panel) return;
    if (this.ready) void this.panel.webview.postMessage(message);
    else this.queue.push(message);
  }

  private postVisible(): void {
    if (this.panel) this.post({ type: 'event', event: 'view/visible', payload: { visible: this.panel.visible } satisfies PanelVisible });
  }

  /** Shows the tab titled [tab] (any group). */
  showTab(tab: string, preserveFocus = false): void {
    this.show(preserveFocus);
    this.post({ type: 'event', event: 'view/showTab', payload: { tab } });
  }

  private options(): vscode.WebviewPanelOptions & vscode.WebviewOptions {
    return {
      enableScripts: true,
      // The frame socket and the tools' state stay alive while another editor tab is in front.
      retainContextWhenHidden: true,
      localResourceRoots: [vscode.Uri.joinPath(this.extensionUri, 'media')],
    };
  }

  private attach(panel: vscode.WebviewPanel): void {
    this.panel = panel;
    panel.iconPath = vscode.Uri.joinPath(this.extensionUri, 'media', 'dockside.svg');
    this.panelDisposables.push(
      panel.webview.onDidReceiveMessage((m: ToExtension) => this.receive(m)),
      // With the context retained, a page behind another editor tab still runs: it lowers the stream to 2 fps.
      panel.onDidChangeViewState(() => this.postVisible()),
      panel.onDidDispose(() => {
        this.panel = undefined;
        this.unsubscribeAll();
        this.connectionListener?.dispose();
        this.connectionListener = undefined;
        this.panelDisposables.splice(0).forEach((d) => d.dispose());
      }),
    );
    this.render();
  }

  private config(): ViewConfig {
    const blocked = this.blocker.reason();
    const state = this.daemon()?.state;
    if (blocked) return { blocked };
    if (!state || state.kind === 'stopped') return { blocked: 'The Dockside daemon is not running.' };
    if (state.kind === 'starting') return { blocked: 'Starting Dockside…' };
    if (state.kind === 'failed') return { blocked: state.message };
    return { frames: state.hello.frames };
  }

  /** Rebuilds the page: the frame socket's port is part of its CSP, so a new daemon needs a new page. */
  private render(): void {
    if (!this.panel) return;
    this.unsubscribeAll();
    this.connectionListener?.dispose();
    this.connectionListener = undefined;
    this.ready = false;
    this.queue = [];
    const state = this.daemon()?.state;
    if (state?.kind === 'running') {
      this.connectionListener = state.connection.onAny((event, payload) => {
        if (this.subscribed.has(event)) this.post({ type: 'event', event, payload });
      });
    }
    this.panel.webview.html = page(this.panel.webview, this.extensionUri, this.config());
  }

  private async receive(message: ToExtension): Promise<void> {
    switch (message.type) {
      case 'ready':
        this.ready = true;
        for (const m of this.queue.splice(0)) void this.panel?.webview.postMessage(m);
        this.postVisible();
        return;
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
    const local = this.local[method];
    if (local) return Promise.resolve(local(params));
    const client = this.daemon();
    if (client?.state.kind !== 'running') return Promise.reject(new RpcError(ErrorCodes.internalError, 'The Dockside daemon is not running.'));
    const request = client.connection.requestRaw(method, params);
    let timer: NodeJS.Timeout | undefined;
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new RpcError(ErrorCodes.timedOut, `${method} got no answer in 30 s`)), 30_000);
    });
    return Promise.race([request, timeout]).finally(() => clearTimeout(timer));
  }

  /** Gated events (logs, network…) are started in the daemon only while the page wants them. */
  private changeSubscriptions(events: string[], on: boolean): void {
    const changed = events.filter((e) => this.subscribed.has(e) !== on);
    for (const e of changed) on ? this.subscribed.add(e) : this.subscribed.delete(e);
    const client = this.daemon();
    if (!changed.length || client?.state.kind !== 'running') return;
    // The extension itself follows process output for the run's terminals: it stays subscribed.
    const topics = on ? changed : changed.filter((t) => t !== 'process/output');
    if (topics.length) void client.connection.request(on ? 'events.subscribe' : 'events.unsubscribe', { topics }).catch(() => undefined);
  }

  private unsubscribeAll(): void {
    if (this.subscribed.size) this.changeSubscriptions([...this.subscribed], false);
    this.subscribed.clear();
  }

  dispose(): void {
    this.panel?.dispose();
    this.connectionListener?.dispose();
    for (const d of this.disposables) d.dispose();
  }
}
