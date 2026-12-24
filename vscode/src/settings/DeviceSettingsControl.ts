// The JetBrains *Device Settings* popup as commands (docs/vscode/run-debug/device-settings.md). Each command takes
// its value as arguments, which is how the device view's popover calls it, or asks for it with a QuickPick or an
// InputBox from the Command Palette. A failure is a warning, as the popup's notification.
import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import * as vscode from 'vscode';
import { type DroppedFile, safeName } from './files';
import type { DaemonClient } from '../daemon/DaemonClient';
import type { DeviceSettingsCapabilities, EditShortcut, PermissionChange } from '../protocol/generated';
import type { RpcConnection } from '../rpc/connection';
import { BIOMETRIC_ACTIONS, type BiometricAction, isLocale, isUrl, parseCoordinates } from './deviceSettings';

type Kind = 'display' | 'iosDisplay' | 'biometric' | 'link';

export class DeviceSettingsControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  /** The last value each toggle was set to, per device: the settings are not read back, as in the plugin. */
  private readonly toggles = new Map<string, boolean>();

  constructor(private readonly daemon: () => DaemonClient | undefined) {
    const register = (id: string, run: (...args: never[]) => unknown) => vscode.commands.registerCommand(id, run);
    this.disposables.push(
      register('dockside.deviceSettings', () => this.menu()),
      register('dockside.setAppearance', (appearance?: 'LIGHT' | 'DARK') => this.setAppearance(appearance)),
      register('dockside.setTextSize', (size?: string) => this.setTextSize(size)),
      register('dockside.toggleIncreaseContrast', (on?: boolean) => this.toggle('contrast', 'increased contrast', on)),
      register('dockside.toggleCleanStatusBar', (on?: boolean) => this.toggle('statusBar', 'the status bar', on)),
      register('dockside.setLocale', (locale?: string) => this.setLocale(locale)),
      register('dockside.resetLocale', () => this.apply('the language', 'display', (c) => c.request('deviceSettings.resetLocale', {}))),
      register('dockside.setLocation', (latitude?: number, longitude?: number) => this.setLocation(latitude, longitude)),
      register('dockside.setPermission', (permission?: string, action?: PermissionChange) => this.setPermission(permission, action)),
      register('dockside.biometrics', (action?: BiometricAction) => this.biometrics(action)),
      register('dockside.sendClipboardToDevice', () => this.sendClipboard()),
      register('dockside.sendFilesToDevice', (files?: unknown) => this.sendFiles(files)),
      register('dockside.editOnDevice', (key: EditShortcut) => this.edit(key)),
      register('dockside.copyClipboardFromDevice', () => this.copyClipboard()),
      register('dockside.openUrlOnDevice', (url?: string) => this.openUrl(url)),
    );
  }

  private connection(): RpcConnection | undefined {
    const client = this.daemon();
    return client?.state.kind === 'running' ? client.state.connection : undefined;
  }

  private async capabilities(): Promise<{ c: RpcConnection; caps: DeviceSettingsCapabilities } | undefined> {
    const c = this.connection();
    if (!c) {
      void vscode.window.showWarningMessage('Dockside is not running.');
      return undefined;
    }
    const caps = await c.request('deviceSettings.capabilities', {});
    if (!caps.platform) {
      void vscode.window.showWarningMessage('Start a simulator or emulator first.', 'Select Device').then((a) => a && vscode.commands.executeCommand('dockside.selectDevice'));
      return undefined;
    }
    return { c, caps };
  }

  /** Runs [action] when the device offers [kind]; a failure is a warning naming [what]. */
  private async apply(what: string, kind: Kind, action: (c: RpcConnection, caps: DeviceSettingsCapabilities) => Promise<unknown>): Promise<boolean> {
    const found = await this.capabilities();
    if (!found) return false;
    const { c, caps } = found;
    if (caps.physicalIos && kind !== 'link') {
      void vscode.window.showInformationMessage(`On a physical ${caps.deviceName ?? 'iPhone'}, Dockside can open links. Change ${what} in the device's Settings app: Apple's tools change it on simulators only.`);
      return false;
    }
    if (kind === 'iosDisplay' && caps.platform !== 'ios') {
      void vscode.window.showInformationMessage(`${what[0].toUpperCase()}${what.slice(1)} is an iOS setting.`);
      return false;
    }
    if (caps.androidPhone && kind === 'biometric') {
      void vscode.window.showInformationMessage('Dockside sends fingerprints to emulators only.');
      return false;
    }
    try {
      await action(c, caps);
      return true;
    } catch (e) {
      void vscode.window.showWarningMessage(`Could not change ${what}`, { detail: e instanceof Error ? e.message : String(e) });
      return false;
    }
  }

  /** Every setting in one list, for the Command Palette. */
  private async menu(): Promise<void> {
    const items: (vscode.QuickPickItem & { command: string })[] = [
      { label: 'Appearance…', command: 'dockside.setAppearance' },
      { label: 'Text Size…', command: 'dockside.setTextSize' },
      { label: 'Toggle Increased Contrast', command: 'dockside.toggleIncreaseContrast' },
      { label: 'Toggle Clean Status Bar', description: '9:41, full battery', command: 'dockside.toggleCleanStatusBar' },
      { label: 'Language…', command: 'dockside.setLocale' },
      { label: 'Reset Language', description: 'follow the system', command: 'dockside.resetLocale' },
      { label: 'Location…', command: 'dockside.setLocation' },
      { label: 'Permission…', command: 'dockside.setPermission' },
      { label: 'Face ID or Fingerprint…', command: 'dockside.biometrics' },
      { label: 'Send Clipboard to Device', command: 'dockside.sendClipboardToDevice' },
      { label: 'Send Files to Device…', description: 'photos, documents', command: 'dockside.sendFilesToDevice' },
      { label: 'Copy Device Clipboard', description: 'to the Mac', command: 'dockside.copyClipboardFromDevice' },
      { label: 'Open URL on Device…', command: 'dockside.openUrlOnDevice' },
    ];
    const chosen = await vscode.window.showQuickPick(items, { placeHolder: 'Device setting' });
    if (chosen) await vscode.commands.executeCommand(chosen.command);
  }

  private async setAppearance(appearance?: 'LIGHT' | 'DARK'): Promise<void> {
    const value = appearance ?? (await vscode.window.showQuickPick([
      { label: 'Light', value: 'LIGHT' as const }, { label: 'Dark', value: 'DARK' as const },
    ], { placeHolder: 'Appearance' }))?.value;
    if (value) await this.apply('the appearance', 'display', (c) => c.request('deviceSettings.setAppearance', { appearance: value }));
  }

  private async setTextSize(size?: string): Promise<void> {
    await this.apply('the text size', 'display', async (c, caps) => {
      const value = size ?? (await vscode.window.showQuickPick(caps.textSizes.map((t) => ({ label: t.label, id: t.id })), { placeHolder: 'Text size' }))?.id;
      if (value) await c.request('deviceSettings.setTextSize', { size: value });
    });
  }

  private async toggle(which: 'contrast' | 'statusBar', what: string, on?: boolean): Promise<void> {
    const c = this.connection();
    const device = c ? (await c.request('device.getState', {})).selected?.id ?? '' : '';
    const key = `${which}:${device}`;
    const value = on ?? !this.toggles.get(key);
    const done = await this.apply(what, which === 'contrast' ? 'iosDisplay' : 'display', (conn) => which === 'contrast'
      ? conn.request('deviceSettings.setIncreaseContrast', { on: value })
      : conn.request('deviceSettings.setCleanStatusBar', { on: value }));
    if (done) {
      this.toggles.set(key, value);
      if (on === undefined) vscode.window.setStatusBarMessage(`${which === 'contrast' ? 'Increased contrast' : 'Clean status bar'} ${value ? 'on' : 'off'}`, 3000);
    }
  }

  private async setLocale(locale?: string): Promise<void> {
    const value = locale ?? await vscode.window.showInputBox({
      prompt: 'The app\'s language; the app restarts to use it',
      value: 'en-US',
      validateInput: (t) => (isLocale(t) ? undefined : 'A language tag such as fr-FR'),
    });
    if (value) await this.apply('the language', 'display', (c) => c.request('deviceSettings.setLocale', { locale: value.trim() }));
  }

  private async setLocation(latitude?: number, longitude?: number): Promise<void> {
    await this.apply('the location', 'display', async (c, caps) => {
      let at = latitude !== undefined && longitude !== undefined ? { latitude, longitude } : undefined;
      if (!at) {
        const custom = { label: 'Custom…', description: 'latitude, longitude' };
        const picked = await vscode.window.showQuickPick<vscode.QuickPickItem & { at?: { latitude: number; longitude: number } }>(
          [...caps.locationPresets.map((p) => ({ label: p.name, description: `${p.latitude}, ${p.longitude}`, at: p })), custom],
          { placeHolder: 'Location' });
        if (!picked) return;
        at = picked.at ?? parseCoordinates(await vscode.window.showInputBox({
          prompt: 'Latitude, longitude',
          placeHolder: '48.8566, 2.3522',
          validateInput: (t) => (parseCoordinates(t) ? undefined : 'Two numbers: a latitude (-90 to 90) and a longitude (-180 to 180)'),
        }) ?? '');
      }
      if (at) await c.request('deviceSettings.setLocation', { latitude: at.latitude, longitude: at.longitude });
    });
  }

  private async setPermission(permission?: string, action?: PermissionChange): Promise<void> {
    await this.apply('the permission', 'display', async (c, caps) => {
      const id = permission ?? (await vscode.window.showQuickPick(caps.permissions.map((p) => ({ label: p.label, id: p.id })), { placeHolder: 'Permission of the app' }))?.id;
      if (!id) return;
      const label = caps.permissions.find((p) => p.id === id)?.label ?? id;
      const change = action ?? (await vscode.window.showQuickPick([
        { label: 'Grant', value: 'GRANT' as const }, { label: 'Revoke', value: 'REVOKE' as const }, { label: 'Reset', value: 'RESET' as const, description: 'the app asks again' },
      ], { placeHolder: label }))?.value;
      if (change) await c.request('deviceSettings.setPermission', { permission: id, action: change });
    });
  }

  private async biometrics(action?: BiometricAction): Promise<void> {
    await this.apply('the biometrics', 'biometric', async (c, caps) => {
      const chosen = action ?? (await vscode.window.showQuickPick(BIOMETRIC_ACTIONS.map((a) => ({ label: a.label, id: a.id })), { placeHolder: caps.biometricName }))?.id;
      if (chosen === 'enroll' || chosen === 'unenroll') await c.request('deviceSettings.setBiometricEnrolled', { enrolled: chosen === 'enroll' });
      else if (chosen) await c.request('deviceSettings.biometricScan', { match: chosen === 'match' });
    });
  }

  private async sendClipboard(): Promise<void> {
    const text = await vscode.env.clipboard.readText();
    if (!text) {
      void vscode.window.showInformationMessage('The clipboard holds no text.');
      return;
    }
    if (await this.apply('the clipboard', 'display', (c) => c.request('deviceSettings.paste', { text }))) {
      vscode.window.setStatusBarMessage('Clipboard sent to the device', 3000);
    }
  }

  /** Adds files to the device: those dropped on it (links, or name and bytes), or those chosen here. */
  private async sendFiles(files?: unknown): Promise<void> {
    const given = Array.isArray(files) ? files as (string | DroppedFile)[] : [];
    const uris = given.filter((f): f is string => typeof f === 'string').map((f) => vscode.Uri.parse(f, true));
    const dropped = given.filter((f): f is DroppedFile => typeof f === 'object' && f !== null && typeof f.name === 'string');
    if (!given.length) uris.push(...await vscode.window.showOpenDialog({ title: 'Send Files to Device', openLabel: 'Send', canSelectMany: true }) ?? []);
    if (!uris.length && !dropped.length) return;
    const c = this.connection();
    if (!c) {
      void vscode.window.showWarningMessage('Dockside is not running.');
      return;
    }
    let folder: string | undefined;
    try {
      if (dropped.length) folder = await fs.mkdtemp(path.join(os.tmpdir(), 'dockside-drop-'));
      const paths = uris.map((u) => u.fsPath);
      for (const [i, f] of dropped.entries()) {
        // Two may have one name.
        const into = path.join(folder!, String(i));
        await fs.mkdir(into);
        const file = path.join(into, safeName(f.name));
        await fs.writeFile(file, new Uint8Array(f.bytes));
        paths.push(file);
      }
      const { where } = await vscode.window.withProgress({ location: vscode.ProgressLocation.Window, title: 'Adding files to the device…' }, () => c.request('deviceSettings.sendFiles', { paths }));
      vscode.window.setStatusBarMessage(where, 5000);
    } catch (e) {
      void vscode.window.showWarningMessage(e instanceof Error ? e.message : String(e));
    } finally {
      if (folder) await fs.rm(folder, { recursive: true, force: true }).catch(() => undefined);
    }
  }

  /**
   * ⌘A, ⌘C, ⌘X or ⌘V on the device view. Sent before anything is waited for, so that it stays in order with the keys
   * typed around it. The daemon asks for the Mac's clipboard when its turn comes.
   */
  private async edit(key: EditShortcut): Promise<void> {
    const name = { selectAll: 'select all', copy: 'copy', cut: 'cut', paste: 'paste' }[key];
    try {
      const c = this.connection();
      if (!c) throw new Error('Dockside is not running.');
      const done = await c.request('deviceSettings.edit', { key });
      if (done.problem) vscode.window.setStatusBarMessage(`Could not ${name} on the device. ${done.problem}`, 6000);
      else if (done.copied) vscode.window.setStatusBarMessage(`Copied from the device (${done.copied} characters)`, 3000);
    } catch (e) {
      void vscode.window.showWarningMessage(`Could not ${name} on the device: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  /** The device's clipboard onto the Mac's. */
  private async copyClipboard(): Promise<void> {
    // The reason goes in the message: a notification shows no `detail`.
    const failed = (what: string, e: unknown) => void vscode.window.showWarningMessage(`${what}: ${e instanceof Error ? e.message : String(e)}`);
    let text: string;
    try {
      const found = await this.capabilities();
      if (!found) return;
      if (found.caps.physicalIos) {
        void vscode.window.showInformationMessage(`Apple's tools can't read the clipboard of a physical ${found.caps.deviceName ?? 'iPhone'}; they read a simulator's.`);
        return;
      }
      ({ text } = await found.c.request('deviceSettings.readClipboard', {}));
    } catch (e) {
      failed('Could not read the device clipboard', e);
      return;
    }
    if (!text) {
      void vscode.window.showInformationMessage('The device clipboard holds no text.');
      return;
    }
    try {
      await vscode.env.clipboard.writeText(text);
      vscode.window.setStatusBarMessage(`Copied the device clipboard (${text.length} characters)`, 3000);
    } catch (e) {
      failed("Could not write to the Mac's clipboard", e);
    }
  }

  private async openUrl(url?: string): Promise<void> {
    const value = url ?? await vscode.window.showInputBox({
      prompt: 'A link to open on the device',
      placeHolder: 'https://example.com or expoapp://explore',
      validateInput: (t) => (!t || isUrl(t) ? undefined : 'A URL with its scheme, such as expoapp://explore'),
    });
    if (value?.trim()) await this.apply('the URL', 'link', (c) => c.request('deviceSettings.openUrl', { url: value.trim() }));
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
