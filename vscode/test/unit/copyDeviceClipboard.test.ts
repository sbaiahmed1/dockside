import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { DaemonClient } from '../../src/daemon/DaemonClient';

const ui = vi.hoisted(() => ({
  commands: new Map<string, (...args: unknown[]) => unknown>(),
  warning: vi.fn(() => Promise.resolve(undefined)),
  info: vi.fn(() => Promise.resolve(undefined)),
  status: vi.fn(),
  writeText: vi.fn((_text: string) => Promise.resolve()),
  readText: vi.fn(() => Promise.resolve('from the Mac')),
}));
vi.mock('vscode', () => ({
  Disposable: { from: () => ({ dispose() {} }) },
  commands: { registerCommand: (id: string, run: (...args: unknown[]) => unknown) => { ui.commands.set(id, run); return { dispose() {} }; }, executeCommand: vi.fn() },
  window: { showWarningMessage: ui.warning, showInformationMessage: ui.info, setStatusBarMessage: ui.status },
  env: { clipboard: { writeText: ui.writeText, readText: ui.readText } },
}));

import { bindEditorRequests } from '../../src/editor/handlers';
import { DeviceSettingsControl } from '../../src/settings/DeviceSettingsControl';

/** Runs Copy Device Clipboard with a daemon that answers each method with [answers], or fails with an Error among them. */
async function copy(answers: Record<string, unknown>): Promise<void> {
  const request = async (method: string) => {
    const answer = answers[method];
    if (answer instanceof Error) throw answer;
    return answer;
  };
  new DeviceSettingsControl(() => ({ state: { kind: 'running', connection: { request } } }) as unknown as DaemonClient);
  await ui.commands.get('dockside.copyClipboardFromDevice')!();
}

const caps = { platform: 'ios', physicalIos: false };

describe('Copy Device Clipboard', () => {
  beforeEach(() => vi.clearAllMocks());

  it("puts the device's text on the Mac's clipboard", async () => {
    await copy({ 'deviceSettings.capabilities': caps, 'deviceSettings.readClipboard': { text: '482913' } });
    expect(ui.writeText).toHaveBeenCalledWith('482913');
    expect(ui.status).toHaveBeenCalledWith('Copied the device clipboard (6 characters)', 3000);
    expect(ui.warning).not.toHaveBeenCalled();
  });

  it('says so when the daemon goes while it asks what the device offers', async () => {
    await copy({ 'deviceSettings.capabilities': new Error('The connection closed') });
    expect(ui.warning).toHaveBeenCalledWith('Could not read the device clipboard: The connection closed');
  });

  it("tells a device that can't be read from a Mac clipboard that can't be written", async () => {
    await copy({ 'deviceSettings.capabilities': caps, 'deviceSettings.readClipboard': new Error('no device') });
    expect(ui.warning).toHaveBeenLastCalledWith('Could not read the device clipboard: no device');
    ui.writeText.mockRejectedValueOnce(new Error('denied'));
    await copy({ 'deviceSettings.capabilities': caps, 'deviceSettings.readClipboard': { text: 'x' } });
    expect(ui.warning).toHaveBeenLastCalledWith("Could not write to the Mac's clipboard: denied");
    expect(ui.status).not.toHaveBeenCalled();
  });
});

/** Presses ⌘ and a key on the device view, with a daemon that answers [edited]. Returns what was sent before anything was waited for. */
async function press(key: string, edited: unknown): Promise<unknown[]> {
  const sent: unknown[] = [];
  const request = async (method: string, params: unknown) => {
    sent.push([method, params]);
    if (edited instanceof Error) throw edited;
    return edited;
  };
  new DeviceSettingsControl(() => ({ state: { kind: 'running', connection: { request } } }) as unknown as DaemonClient);
  const done = ui.commands.get('dockside.editOnDevice')!(key);
  const first = [...sent];
  await done;
  expect(sent).toEqual(first);
  return first;
}

describe('Shortcuts on the device view', () => {
  beforeEach(() => vi.clearAllMocks());

  it('sends the shortcut at once, ahead of the keys typed after it', async () => {
    expect(await press('paste', {})).toEqual([['deviceSettings.edit', { key: 'paste' }]]);
    expect(await press('selectAll', {})).toEqual([['deviceSettings.edit', { key: 'selectAll' }]]);
    expect(ui.status).not.toHaveBeenCalled();
  });

  it('says what was copied, or why not', async () => {
    await press('copy', { copied: 4 });
    expect(ui.status).toHaveBeenLastCalledWith('Copied from the device (4 characters)', 3000);
    await press('cut', { problem: 'No text is selected.' });
    expect(ui.status).toHaveBeenLastCalledWith('Could not cut on the device. No text is selected.', 6000);
    await press('copy', new Error('gone'));
    expect(ui.warning).toHaveBeenLastCalledWith('Could not copy on the device: gone');
  });

  it("gives the daemon the Mac's clipboard, and takes what the app copied", async () => {
    const handlers = new Map<string, (params: unknown) => unknown>();
    const connection = { onRequest: (method: string, run: (params: unknown) => unknown) => { handlers.set(method, run); return { dispose() {} }; } };
    bindEditorRequests(connection as never, {} as never, (() => undefined) as never, {} as never);
    expect(await handlers.get('editor.readClipboard')!({})).toEqual({ text: 'from the Mac' });
    await handlers.get('editor.writeClipboard')!({ text: '4711' });
    expect(ui.writeText).toHaveBeenCalledWith('4711');
  });
});
