// The Design overlay's commands (docs/vscode/inspect/design-overlay.md): choosing an image file, a Figma frame from
// its link, pasting (done by the Design tab's page, which receives the clipboard's picture), showing or hiding the
// design. The daemon keeps the designs in .dockside/design; the page draws them over the device.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import { secretKey } from '../editor/handlers';
import type { DesignSet } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { FIGMA_TOKEN } from '../settings/rules';

export const IMAGE_EXTENSIONS = ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'];

export class DesignControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    private readonly secrets: vscode.SecretStorage,
    private readonly showTool: (tab: string) => void,
    /** Shows a line in the Design tab's status (the result of a command started there). */
    private readonly status: (text: string) => void,
  ) {
    this.disposables.push(
      vscode.commands.registerCommand('dockside.design.chooseImage', (everyScreen?: boolean) => this.chooseImage(!!everyScreen)),
      vscode.commands.registerCommand('dockside.design.pasteImage', () => this.pasteImage()),
      vscode.commands.registerCommand('dockside.design.figmaFrame', (everyScreen?: boolean) => this.figmaFrame(!!everyScreen)),
      vscode.commands.registerCommand('dockside.design.forgetFigmaToken', () => this.forgetToken(true)),
      vscode.commands.registerCommand('dockside.design.toggle', () => this.toggle()),
    );
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  private async chooseImage(everyScreen: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const files = await vscode.window.showOpenDialog({
      title: everyScreen ? 'Design for Every Screen' : 'Design for This Screen',
      canSelectMany: false,
      filters: { Images: IMAGE_EXTENSIONS },
    });
    const file = files?.[0];
    if (!file) return;
    await this.report(c.request('design.setImage', { everyScreen, path: file.fsPath }));
  }

  /** VS Code's clipboard API reads text only: the picture is pasted into the Design tab, whose page receives it. */
  private pasteImage(): void {
    this.showTool('Design');
    this.status(`Press ${process.platform === 'darwin' ? '⌘V' : 'Ctrl+V'} here to paste the picture. In Figma: select the frame, then Copy as PNG (⇧⌘C).`);
  }

  private async figmaFrame(everyScreen: boolean): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const link = await vscode.window.showInputBox({
      title: 'Figma Frame',
      prompt: 'Link to the frame (in Figma: right-click the frame › Copy/Paste as › Copy link to selection)',
      placeHolder: 'https://www.figma.com/design/…?node-id=12-34',
      ignoreFocusOut: true,
      validateInput: (v) => (!v.trim() || /node-id=/.test(v) ? undefined : 'Not a link to a Figma frame: it needs a node-id.'),
    });
    if (!link?.trim()) return;
    const key = secretKey(FIGMA_TOKEN);
    let token = await this.secrets.get(key);
    if (!token) {
      token = (await vscode.window.showInputBox({
        title: 'Figma Personal Access Token',
        prompt: 'Create one in Figma under Settings, Security, Personal access tokens (read access to files is enough). VS Code keeps it in its secret storage.',
        password: true,
        ignoreFocusOut: true,
      }))?.trim();
      if (!token) return;
      await this.secrets.store(key, token);
    }
    this.status('Asking Figma for the frame…');
    const set = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'Asking Figma for the frame…' }, () =>
      c.request('design.importFigma', { everyScreen, link: link.trim(), token: token! }).then(
        (r) => r,
        (e: Error) => e,
      ));
    if (set instanceof Error) {
      this.status(set.message);
      if (/403/.test(set.message)) {
        const choice = await vscode.window.showErrorMessage(set.message, 'Forget Token');
        if (choice === 'Forget Token') await this.forgetToken(false);
      } else {
        void vscode.window.showErrorMessage(set.message);
      }
      return;
    }
    this.status(`Imported the frame from Figma (${set.width}×${set.height}).`);
  }

  private async forgetToken(say: boolean): Promise<void> {
    await this.secrets.delete(secretKey(FIGMA_TOKEN));
    if (say) void vscode.window.showInformationMessage('Dockside forgot the Figma token.');
  }

  private async toggle(): Promise<void> {
    const c = this.connection();
    if (!c) return;
    const state = await c.request('design.state', {});
    await c.request('design.setVisible', { visible: !state.settings.visible });
  }

  private async report(request: Promise<DesignSet>): Promise<void> {
    try {
      await request;
    } catch (e) {
      this.status((e as Error).message);
    }
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
