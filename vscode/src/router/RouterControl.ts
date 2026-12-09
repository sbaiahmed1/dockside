// The router outside the device view (docs/vscode/run-debug/router.md): the commands, and the watch on Expo Router's
// routes folder. The daemon does not watch files (that is the IDE's job), so the extension watches the folder and
// asks the daemon to read it again when a file is added, removed or renamed.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { Route } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { routeChoices, type RouteChoice } from './routes';

export class RouterControl implements vscode.Disposable {
  private routes: string[] = [];
  private current?: Route;
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    /** The React Native app's folder, whose routes folder is watched. */
    private readonly appRoot: () => string | undefined,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.openRoute', (target?: string) => this.open(target)),
      vscode.commands.registerCommand('dockside.navigateBack', () => this.connection()?.request('router.back', {})),
    );
  }

  bind(connection: RpcConnection): vscode.Disposable {
    let timer: NodeJS.Timeout | undefined;
    const refresh = () => {
      clearTimeout(timer);
      timer = setTimeout(() => void connection.request('router.refreshRoutes', {}).then(({ routes }) => (this.routes = routes), () => undefined), 300);
    };
    // Both places Expo Router reads routes from (ExpoRoutes.appDirectory); a folder that is not the routes folder only
    // costs a read that finds nothing.
    const root = this.appRoot();
    const watcher = root ? vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(vscode.Uri.file(root), '{src/app,app}/**/*'), false, true, false) : undefined;
    watcher?.onDidCreate(refresh);
    watcher?.onDidDelete(refresh);
    void connection.request('router.state', {}).then((state) => {
      this.routes = state.routes;
      this.current = state.current;
    }, () => undefined);
    const changed = connection.on('router/changed', (e) => {
      this.routes = e.routes;
      this.current = e.current;
    });
    return new vscode.Disposable(() => {
      clearTimeout(timer);
      watcher?.dispose();
      changed.dispose();
    });
  }

  daemonChanged(running: boolean): void {
    if (running) return;
    this.routes = [];
    this.current = undefined;
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  /** Opens [target], or asks for one: a known route, or a path, deep link or route names typed in the picker. */
  private async open(target?: string): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const chosen = target ?? await this.pick();
    if (chosen?.trim()) await c.request('router.open', { target: chosen.trim() });
  }

  private pick(): Promise<string | undefined> {
    const qp = vscode.window.createQuickPick<RouteChoice>();
    qp.placeholder = 'A route, a path such as /explore, a deep link, or route names';
    qp.matchOnDescription = false;
    const update = () => (qp.items = routeChoices(this.routes, qp.value, this.current?.display));
    update();
    qp.onDidChangeValue(update);
    return new Promise((resolve) => {
      qp.onDidAccept(() => {
        resolve(qp.selectedItems[0]?.target ?? qp.value);
        qp.hide();
      });
      qp.onDidHide(() => {
        resolve(undefined);
        qp.dispose();
      });
      qp.show();
    });
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
