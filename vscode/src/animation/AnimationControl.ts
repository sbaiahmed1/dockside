// The Animations tab's commands (docs/vscode/inspect/animations.md): Reanimated's clock slowed, paused, stepped and
// put back to normal from the Command Palette, the touch areas shown or hidden, and the setting that also slows
// Android's native animations. The daemon keeps the clock; the tab and the device view show it.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { AnimationClock } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { SPEEDS, speedLabel } from './speeds';

export const SLOW_NATIVE = 'dockside.animations.slowAndroidNative';

export class AnimationControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];

  constructor(private readonly daemon: () => DaemonClient | undefined, private readonly showTool: (tab: string) => void) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.animations.speed', () => this.chooseSpeed()),
      vscode.commands.registerCommand('dockside.animations.pause', () => this.togglePause()),
      vscode.commands.registerCommand('dockside.animations.step', (frames?: number) => this.report(this.connection()?.request('animation.step', { frames: frames ?? 1 }))),
      vscode.commands.registerCommand('dockside.animations.normal', () => this.report(this.connection()?.request('animation.reset', {}))),
      vscode.commands.registerCommand('dockside.touchAreas.toggle', () => this.toggleTouchAreas()),
      // The tab's checkbox: the setting, in the user's settings, which then tells the daemon.
      vscode.commands.registerCommand('dockside.animations.setSlowNative', (on: boolean) =>
        vscode.workspace.getConfiguration().update(SLOW_NATIVE, !!on, vscode.ConfigurationTarget.Global)),
      vscode.workspace.onDidChangeConfiguration((e) => {
        if (e.affectsConfiguration(SLOW_NATIVE)) void this.sendSlowNative(this.connection());
      }),
    );
  }

  /** A new daemon starts with Android's animations slowed too: tell it the setting. */
  bind(connection: RpcConnection): vscode.Disposable {
    void this.sendSlowNative(connection);
    return new vscode.Disposable(() => undefined);
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  private async sendSlowNative(c: RpcConnection | undefined): Promise<void> {
    const on = vscode.workspace.getConfiguration().get<boolean>(SLOW_NATIVE, true);
    await c?.request('animation.setSlowNative', { on }).catch(() => undefined);
  }

  private async chooseSpeed(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const now = (await c.request('animation.state', {})).clock.speed;
    const picked = await vscode.window.showQuickPick(
      SPEEDS.map((speed) => ({ label: speedLabel(speed), description: speed === 1 ? 'normal' : `${Math.round(1 / speed)} times slower`, picked: speed === now, speed })),
      { title: 'Animation Speed', placeHolder: 'Every Reanimated animation runs on this clock' },
    );
    if (picked) await this.report(c.request('animation.setSpeed', { speed: picked.speed }));
  }

  private async togglePause(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const { clock } = await c.request('animation.state', {});
    await this.report(c.request('animation.setPaused', { paused: !clock.paused }));
  }

  private async toggleTouchAreas(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const { touchAreas } = await c.request('animation.state', {});
    await c.request('touchAreas.setShown', { on: !touchAreas.shown });
    if (!touchAreas.shown) this.showTool('Animations');
  }

  /** The clock's error ("This app does not use Reanimated.") is told where the command ran. */
  private async report(request: Promise<AnimationClock> | undefined): Promise<void> {
    const clock = await request?.catch((e: Error) => ({ error: e.message }) as Partial<AnimationClock>);
    if (clock?.error) void vscode.window.showWarningMessage(clock.error);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
