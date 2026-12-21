// Copy Error and Fix in Chat as commands (src/chat/ErrorChatCommands.ts), with VS Code and the daemon stubbed.
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { DaemonClient } from '../../src/daemon/DaemonClient';
import type { LogLine } from '../../src/protocol/generated';

const ui = vi.hoisted(() => ({
  commands: new Map<string, (entry?: unknown) => Promise<void>>(),
  executeCommand: vi.fn((..._args: unknown[]) => Promise.resolve()),
  info: vi.fn(),
  error: vi.fn(),
  status: vi.fn(),
  writeText: vi.fn((_text: string) => Promise.resolve()),
}));
vi.mock('vscode', () => ({
  commands: { registerCommand: (id: string, run: (entry?: unknown) => Promise<void>) => { ui.commands.set(id, run); return { dispose() {} }; }, executeCommand: ui.executeCommand },
  window: { showInformationMessage: ui.info, showErrorMessage: ui.error, setStatusBarMessage: ui.status },
  env: { clipboard: { writeText: ui.writeText } },
  Uri: { file: (path: string) => ({ path }) },
}));

import { registerErrorChatCommands } from '../../src/chat/ErrorChatCommands';

const root = '/work/shop';
const line = (text: string, level: LogLine['level'] = 'error', file?: string): LogLine => ({
  level, text, timestamp: 0,
  stack: file ? [{ functionName: 'Total', file, line: 12, column: 20, projectSource: true }] : [],
});

/** Runs [command] with a daemon that answers each method with [answers] (an Error among them fails); none: it is not running. */
async function run(command: string, answers?: Record<string, unknown>, entry?: LogLine): Promise<void> {
  const request = async (method: string) => {
    const answer = answers![method];
    if (answer instanceof Error) throw answer;
    return answer;
  };
  registerErrorChatCommands(() => (answers ? { state: { kind: 'running', connection: { request } } } as unknown as DaemonClient : undefined), () => root);
  await ui.commands.get(command)!(entry);
}

const router = { current: { display: '/cart' } };

describe('Copy Error and Fix in Chat', () => {
  beforeEach(() => vi.clearAllMocks());

  it('takes the latest error of the log, with the screen', async () => {
    await run('dockside.copyError', { 'router.state': router, 'log.get': { entries: [line('old'), line('newest'), line('later, not an error', 'info')] } });
    expect(ui.writeText).toHaveBeenCalledWith('newest\n\nScreen: /cart');
  });

  it('takes the error of the row it was called on', async () => {
    await run('dockside.copyError', { 'router.state': new Error('no router'), 'log.get': { entries: [line('newest')] } }, line('this one'));
    expect(ui.writeText).toHaveBeenCalledWith('this one');
  });

  it('says why there is no error to take', async () => {
    await run('dockside.fixInChat');
    expect(ui.info).toHaveBeenLastCalledWith('Dockside is not running, so there is no log to read the error from.');
    await run('dockside.fixInChat', { 'log.get': new Error('closed') });
    expect(ui.error).toHaveBeenLastCalledWith('Could not read the log: closed');
    await run('dockside.fixInChat', { 'log.get': { entries: [line('fine', 'info')] } });
    expect(ui.info).toHaveBeenLastCalledWith('The app has logged no error.');
    expect(ui.writeText).not.toHaveBeenCalled();
    expect(ui.executeCommand).not.toHaveBeenCalled();
  });

  it('opens the chat with a draft and the line that threw, and copies the request', async () => {
    await run('dockside.fixInChat', { 'router.state': router }, line('boom', 'error', `${root}/src/Total.tsx`));
    const [command, options] = ui.executeCommand.mock.calls[0] as [string, { query: string; isPartialQuery: boolean; attachFiles: unknown[] }];
    expect(command).toBe('workbench.action.chat.open');
    expect(options.isPartialQuery).toBe(true);
    expect(options.attachFiles).toEqual([{ uri: { path: `${root}/src/Total.tsx` }, range: { startLineNumber: 12, startColumn: 1, endLineNumber: 12, endColumn: 2 ** 30 } }]);
    // A plain object: VS Code does not convert a vscode.Range inside the options, and the chat would see no range.
    expect(Object.getPrototypeOf((options.attachFiles[0] as { range: object }).range)).toBe(Object.prototype);
    expect(ui.writeText).toHaveBeenCalledWith(options.query);
  });

  it('attaches nothing without a project frame, and leaves the request on the clipboard when no chat opens', async () => {
    ui.executeCommand.mockRejectedValueOnce(new Error("command 'workbench.action.chat.open' not found"));
    await run('dockside.fixInChat', { 'router.state': router }, line('boom'));
    expect((ui.executeCommand.mock.calls[0][1] as { attachFiles: unknown[] }).attachFiles).toEqual([]);
    expect(ui.writeText).toHaveBeenCalledOnce();
    expect(ui.info).toHaveBeenCalledWith('No chat is available in this VS Code. The error and a request to fix it are on the clipboard.');
    expect(ui.status).not.toHaveBeenCalled();
  });
});
