import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { DaemonClient } from '../../src/daemon/DaemonClient';

const ui = vi.hoisted(() => ({
  commands: new Map<string, (...args: unknown[]) => unknown>(),
  warning: vi.fn(() => Promise.resolve(undefined)),
  info: vi.fn(() => Promise.resolve(undefined)),
  status: vi.fn(),
  writeText: vi.fn((_text: string) => Promise.resolve()),
}));
vi.mock('vscode', () => ({
  commands: { registerCommand: (id: string, run: (...args: unknown[]) => unknown) => { ui.commands.set(id, run); return { dispose() {} }; }, executeCommand: vi.fn() },
  window: { showWarningMessage: ui.warning, showInformationMessage: ui.info, setStatusBarMessage: ui.status },
  env: { clipboard: { writeText: ui.writeText } },
}));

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
