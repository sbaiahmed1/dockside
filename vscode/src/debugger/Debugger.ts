// The JavaScript debugger: VS Code's js-debug attached to the app through the daemon's DevTools proxy
// (docs/vscode/run-debug/debugger.md). The daemon decides when (each app connection, if dockside.debugger.autoAttach);
// this side starts and stops the sessions.
import { randomUUID } from 'node:crypto';
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { DebugTarget, DebuggerState } from '../protocol/generated';
import { attachConfiguration, SESSION_KEY } from './config';
import type { RpcConnection } from '../rpc/connection';

export class DebuggerControl implements vscode.Disposable {
  /** Sessions Dockside started, by the id the daemon knows them by. */
  private readonly sessions = new Map<string, vscode.DebugSession>();
  private readonly disposables: vscode.Disposable[];

  constructor(private readonly daemon: () => DaemonClient | undefined) {
    this.disposables = [
      vscode.commands.registerCommand('dockside.attachDebugger', () => this.request('debugger.attach')),
      vscode.commands.registerCommand('dockside.detachDebugger', () => this.request('debugger.detach')),
      vscode.debug.onDidTerminateDebugSession((s) => this.terminated(s)),
    ];
    this.setContext({ attached: false, canAttach: false });
  }

  bind(connection: RpcConnection): vscode.Disposable {
    void connection.request('debugger.getState', {}).then((s) => this.setContext(s), () => undefined);
    return vscode.Disposable.from(
      connection.onRequest('editor.startDebugging', (target) => this.start(target)),
      connection.onRequest('editor.stopDebugging', async ({ sessionId }) => {
        const session = this.sessions.get(sessionId);
        this.sessions.delete(sessionId);
        if (session) await vscode.debug.stopDebugging(session);
        return {};
      }),
      connection.on('debugger/state', (s) => this.setContext(s)),
    );
  }

  daemonChanged(running: boolean): void {
    if (running) return;
    // The daemon's proxy went with it.
    for (const session of this.sessions.values()) void vscode.debug.stopDebugging(session);
    this.sessions.clear();
    this.setContext({ attached: false, canAttach: false });
  }

  private async start(target: DebugTarget): Promise<{ sessionId?: string }> {
    const token = randomUUID();
    const started = new Promise<vscode.DebugSession | undefined>((resolve) => {
      const timer = setTimeout(() => {
        sub.dispose();
        resolve(undefined);
      }, 15_000);
      const sub = vscode.debug.onDidStartDebugSession((s) => {
        if (s.configuration[SESSION_KEY] !== token) return;
        clearTimeout(timer);
        sub.dispose();
        resolve(s);
      });
    });
    const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(target.appRoot));
    const ok = await vscode.debug.startDebugging(folder, attachConfiguration(target, token), { suppressDebugToolbar: false });
    const session = ok ? await started : undefined;
    if (!session) return {};
    this.sessions.set(token, session);
    return { sessionId: token };
  }

  private terminated(session: vscode.DebugSession): void {
    const token = session.configuration[SESSION_KEY] as string | undefined;
    if (!token || this.sessions.get(token) !== session) return;
    this.sessions.delete(token);
    const d = this.daemon();
    if (d?.state.kind === 'running') void d.state.connection.request('debugger.sessionEnded', { sessionId: token }).catch(() => undefined);
  }

  private async request(method: 'debugger.attach' | 'debugger.detach'): Promise<void> {
    const d = this.daemon();
    if (d?.state.kind !== 'running') {
      void vscode.window.showInformationMessage('Dockside is not running.');
      return;
    }
    if (method === 'debugger.attach') {
      const state = await d.state.connection.request('debugger.getState', {});
      if (!state.canAttach) {
        void vscode.window.showInformationMessage('The app is not connected: run it first.');
        return;
      }
    }
    await d.state.connection.request(method, {});
  }

  private setContext(s: Partial<DebuggerState>): void {
    void vscode.commands.executeCommand('setContext', 'dockside.debuggerAttached', !!s.attached);
    void vscode.commands.executeCommand('setContext', 'dockside.appConnected', !!s.canAttach);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
