// The Figma token of the design overlay, kept in VS Code's secret storage and never in settings.json
// (docs/vscode/foundations/settings.md, "Not settings").
import * as vscode from 'vscode';
import { secretKey } from '../editor/handlers';
import { FIGMA_TOKEN } from './rules';

/** Asks for the Figma token and keeps it in VS Code's secret storage; an empty answer removes it. */
export async function setFigmaToken(secrets: vscode.SecretStorage): Promise<void> {
  const key = secretKey(FIGMA_TOKEN);
  const had = (await secrets.get(key)) !== undefined;
  const token = await vscode.window.showInputBox({
    title: 'Figma Personal Access Token',
    prompt: had
      ? 'A token is saved. Enter a new one, or leave empty and press Enter to remove it.'
      : 'Create one in Figma under Settings, Security, Personal access tokens (read access to files is enough).',
    password: true,
    ignoreFocusOut: true,
  });
  if (token === undefined) return;
  if (token.trim()) {
    await secrets.store(key, token.trim());
    void vscode.window.showInformationMessage('Dockside saved the Figma token.');
  } else if (had) {
    await secrets.delete(key);
    void vscode.window.showInformationMessage('Dockside removed the Figma token.');
  }
}
