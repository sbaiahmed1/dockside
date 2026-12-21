// "Copy Error" and "Fix in Chat" on a JavaScript error in the Logs view, or on the latest error from the Command Palette.
// Fix in Chat opens VS Code's chat with the error, its project frames and the current screen, and attaches the file that
// threw it; the person sends it. The request also goes on the clipboard, for when no chat opens.
import * as vscode from 'vscode';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { LogLine } from '../protocol/generated';
import { errorReport, fixPrompt, projectFrames } from './errorReport';

/** VS Code's command that opens the chat with a query (IChatViewOpenOptions in chatActions.ts). */
const CHAT_OPEN = 'workbench.action.chat.open';

export function registerErrorChatCommands(daemon: () => DaemonClient | undefined, root: () => string | undefined): vscode.Disposable[] {
  const route = async (): Promise<string | undefined> => {
    const client = daemon();
    if (client?.state.kind !== 'running') return undefined;
    try {
      return (await client.state.connection.request('router.state', {})).current?.display;
    } catch {
      return undefined;
    }
  };
  /** The error the Logs view passed, else the latest one in the log. */
  const errorOf = async (entry?: LogLine): Promise<LogLine | undefined> => {
    if (entry) return entry;
    const client = daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showInformationMessage('Dockside is not running, so there is no log to read the error from.');
      return undefined;
    }
    let entries: LogLine[];
    try {
      entries = (await client.state.connection.request('log.get', {})).entries;
    } catch (e) {
      void vscode.window.showErrorMessage(`Could not read the log: ${e instanceof Error ? e.message : String(e)}`);
      return undefined;
    }
    const latest = entries.filter((e) => e.level === 'error').pop();
    if (!latest) void vscode.window.showInformationMessage('The app has logged no error.');
    return latest;
  };
  return [
    vscode.commands.registerCommand('dockside.copyError', async (passed?: LogLine) => {
      const entry = await errorOf(passed);
      if (!entry) return;
      await vscode.env.clipboard.writeText(errorReport(entry, { root: root(), route: await route() }));
      vscode.window.setStatusBarMessage('Dockside: error copied', 3000);
    }),
    vscode.commands.registerCommand('dockside.fixInChat', async (passed?: LogLine) => {
      const entry = await errorOf(passed);
      if (!entry) return;
      const options = { root: root(), route: await route() };
      const query = fixPrompt(entry, options);
      const top = projectFrames(entry)[0];
      const attachFiles = top
        // The whole line that threw, up to the start of the next: an empty range would attach no text.
        ? [{ uri: vscode.Uri.file(top.file), range: new vscode.Range(Math.max(0, top.line - 1), 0, Math.max(1, top.line), 0) }]
        : [];
      // Always on the clipboard too: the chat command can return without opening a chat (a Chat view that is hidden or
      // not registered) and without an error, so a failure cannot be told apart from success.
      await vscode.env.clipboard.writeText(query);
      try {
        // A partial query: the chat shows it, with the file attached, and the person sends it.
        await vscode.commands.executeCommand(CHAT_OPEN, { query, isPartialQuery: true, attachFiles });
        vscode.window.setStatusBarMessage('Dockside: the request is on the clipboard, and in the chat if one opened', 5000);
      } catch {
        void vscode.window.showInformationMessage('No chat is available in this VS Code. The error and a request to fix it are on the clipboard.');
      }
    }),
  ];
}
