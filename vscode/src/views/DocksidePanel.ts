// The Dockside panel: one webview view in the Secondary Side Bar, docked on the right as the JetBrains tool window is
// (the device, then the tools in groups of tabs). It forwards the webview's requests to the daemon, its subscribed
// events back, and answers the few `view.*` requests the extension keeps (docs/vscode/foundations/webview-ui.md,
// "Message bus").
import * as vscode from 'vscode';
import type { DaemonClient, DaemonState } from '../daemon/DaemonClient';
import { ErrorCodes, RpcError } from '../rpc/connection';
import type { PanelVisible, ToExtension, ToWebview, ViewConfig } from '../webview-messages';
import { page } from './page';

/** The webview view, in the `dockside` view container of the Secondary Side Bar (package.json). */
export const VIEW_ID = 'dockside.panel';

export interface Blocker {
  /** Why the panel cannot work, or undefined when it can. */
  reason(): string | undefined;
  readonly onDidChange: vscode.Event<void>;
}

/** Requests the extension answers itself (the run's output it keeps). */
export type LocalRequests = Record<string, (params: unknown) => unknown | Promise<unknown>>;

export class DocksidePanel implements vscode.WebviewViewProvider, vscode.Disposable {
  private panel?: vscode.WebviewView;
  private readonly subscribed = new Set<string>();
  private readonly disposables: vscode.Disposable[] = [];
  private readonly panelDisposables: vscode.Disposable[] = [];
  private connectionListener?: vscode.Disposable;
  /** Messages for a page that is still loading: posted once it says it is ready. */
  private queue: ToWebview[] = [];
  private ready = false;
  /** A tab asked for before VS Code created the view: shown once it has a page. */
  private pendingTab?: string;

  constructor(
    private readonly extensionUri: vscode.Uri,
    private readonly daemon: () => DaemonClient | undefined,
    private readonly blocker: Blocker,
    onDaemonChange: vscode.Event<DaemonState>,
    private readonly local: LocalRequests,
  ) {
    this.disposables.push(onDaemonChange(() => this.render()), blocker.onDidChange(() => this.render()));
  }

  /** The view has a page (VS Code resolved it and has not disposed of it). */
  get isOpen(): boolean {
    return !!this.panel;
  }

  /** Shown: its side bar is open and Dockside is the view in front there. */
  get visible(): boolean {
    return !!this.panel?.visible;
  }

  /** Shows the view in its side bar, opening the bar if needed. */
  show(preserveFocus = false): void {
    if (this.panel) {
      this.panel.show(preserveFocus);
      return;
    }
    // Not resolved yet: the view's focus command opens the bar and resolves it.
    void Promise.resolve(vscode.commands.executeCommand(`${VIEW_ID}.focus`)).then(() => {
      if (preserveFocus) return vscode.commands.executeCommand('workbench.action.focusActiveEditorGroup');
    });
  }

  /** VS Code creating the view's page: the first time it is shown, and again after it was disposed. */
  resolveWebviewView(view: vscode.WebviewView): void {
    view.webview.options = {
      enableScripts: true,
      localResourceRoots: [vscode.Uri.joinPath(this.extensionUri, 'media')],
    };
    this.attach(view);
  }

  /** How the view is registered: its page and the frame socket stay alive while another view is in front. */
  static readonly registration: { webviewOptions: { retainContextWhenHidden: boolean } } = { webviewOptions: { retainContextWhenHidden: true } };

  /** Sends a message to the page; kept until it is ready. */
  post(message: ToWebview): void {
    if (!this.panel) return;
    if (this.ready) void this.panel.webview.postMessage(message);
    else this.queue.push(message);
  }

  /** Whether the panel is shown, for the daemon's stream rate (`device.setPanelVisible`). */
  private tellDaemonVisible(): void {
    const client = this.daemon();
    if (client?.state.kind !== 'running') return;
    void client.connection.request('device.setPanelVisible', { visible: !!this.panel?.visible }).catch(() => undefined);
  }

  private postVisible(): void {
    if (this.panel) this.post({ type: 'event', event: 'view/visible', payload: { visible: this.panel.visible } satisfies PanelVisible });
  }

  /** Shows the tab titled [tab] (any group). */
  showTab(tab: string, preserveFocus = false): void {
    if (!this.panel) this.pendingTab = tab;
    this.show(preserveFocus);
    this.post({ type: 'event', event: 'view/showTab', payload: { tab } });
  }

  private attach(panel: vscode.WebviewView): void {
    this.panel = panel;
    this.panelDisposables.push(
      panel.webview.onDidReceiveMessage((m: ToExtension) => this.receive(m)),
      // With the context retained, a page behind another view or in a closed bar still runs: it lowers the stream
      // to 2 fps. The daemon is told directly as well: a hidden page may be throttled too much to tell it in time.
      panel.onDidChangeVisibility(() => {
        this.postVisible();
        this.tellDaemonVisible();
      }),
      panel.onDidDispose(() => {
        this.panel = undefined;
        this.tellDaemonVisible();
        // A closed page cannot say it stopped watching the component tree.
        const client = this.daemon();
        if (client?.state.kind === 'running') {
          for (const owner of ['panel', 'panel-styles']) void client.connection.requestRaw('components.watch', { owner, on: false }).catch(() => undefined);
        }
        this.unsubscribeAll();
        this.connectionListener?.dispose();
        this.connectionListener = undefined;
        this.panelDisposables.splice(0).forEach((d) => d.dispose());
      }),
    );
    this.render();
    if (this.pendingTab) {
      this.post({ type: 'event', event: 'view/showTab', payload: { tab: this.pendingTab } });
      this.pendingTab = undefined;
    }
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
      // A new daemon starts with the panel shown: it learns the real state here.
      this.tellDaemonVisible();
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
    this.connectionListener?.dispose();
    for (const d of this.disposables) d.dispose();
  }
}
