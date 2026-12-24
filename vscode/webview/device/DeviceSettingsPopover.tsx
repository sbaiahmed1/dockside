// The device's settings in a popover over the device view (docs/vscode/run-debug/device-settings.md), the webview
// counterpart of the plugin's DeviceSettingsPopup. Every control applies at once through the matching command, which
// shows a warning when the change fails; a cabled iPhone gets links only.
import { useEffect, useRef, useState } from 'react';
import type { DeviceSettingsCapabilities } from '../../src/protocol/generated';
import { command, request } from '../bus';
import { Icon } from '../Toolbar';

/** What was chosen, per device, while the page lives: the settings are not read back from the device. */
interface Chosen { appearance?: 'LIGHT' | 'DARK'; contrast: boolean; cleanBar: boolean; locale: string; permission: string; url: string }
const chosen = new Map<string, Chosen>();
const FIRST: Chosen = { contrast: false, cleanBar: false, locale: 'en-US', permission: 'CAMERA', url: '' };

export function DeviceSettingsPopover({ onClose }: { onClose(): void }) {
  const [caps, setCaps] = useState<DeviceSettingsCapabilities | undefined>();
  const [state, setState] = useState<Chosen>(FIRST);
  const { appearance, contrast, cleanBar, locale, permission, url } = state;
  const update = (change: Partial<Chosen>) => setState((s) => {
    const next = { ...s, ...change };
    if (caps?.deviceId) chosen.set(caps.deviceId, next);
    return next;
  });
  const setAppearance = (appearance: 'LIGHT' | 'DARK') => update({ appearance });
  const setContrast = (contrast: boolean) => update({ contrast });
  const setCleanBar = (cleanBar: boolean) => update({ cleanBar });
  const setLocale = (locale: string) => update({ locale });
  const setPermission = (permission: string) => update({ permission });
  const setUrl = (url: string) => update({ url });
  const root = useRef<HTMLDivElement>(null);

  useEffect(() => {
    void request('deviceSettings.capabilities', {}).then((c) => {
      setCaps(c);
      setState((c.deviceId && chosen.get(c.deviceId)) || FIRST);
    }, () => undefined);
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && onClose();
    const onDown = (e: PointerEvent) => {
      const target = e.target as HTMLElement;
      if (!root.current?.contains(target) && !target.closest('.device-settings-toggle')) onClose();
    };
    window.addEventListener('keydown', onKey);
    window.addEventListener('pointerdown', onDown);
    root.current?.focus();
    return () => {
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('pointerdown', onDown);
    };
  }, [onClose]);

  if (!caps) return <div className="device-settings" ref={root} tabIndex={-1}><p className="muted-inline">Loading…</p></div>;
  if (!caps.platform) {
    return (
      <div className="device-settings" ref={root} tabIndex={-1} role="dialog" aria-label="Device Settings">
        <p className="muted-inline">Start a simulator or emulator to change its settings.</p>
      </div>
    );
  }
  const full = !caps.physicalIos;
  const openUrl = () => url.trim() && command('dockside.openUrlOnDevice', url.trim());
  return (
    <div className="device-settings" ref={root} tabIndex={-1} role="dialog" aria-label="Device Settings">
      <div className="device-settings-title">
        <span>Device Settings</span>
        <button className="toolbar-button" title="Close" aria-label="Close" onClick={onClose}><Icon name="close" /></button>
      </div>
      {!full && (
        <p className="muted-inline">
          On a physical {caps.deviceName ?? 'iPhone'}, Dockside can open links. Appearance, text size, language, location,
          permissions and Face ID are changed in the device's Settings app: Apple's tools change them on simulators only.
        </p>
      )}
      {full && (
        <fieldset>
          <legend>Display</legend>
          <div className="settings-row">
            <span className="settings-label">Appearance</span>
            <div className="segmented" role="radiogroup" aria-label="Appearance">
              {(['LIGHT', 'DARK'] as const).map((a) => (
                <button key={a} role="radio" aria-checked={appearance === a} className={appearance === a ? 'selected' : ''}
                  onClick={() => { setAppearance(a); command('dockside.setAppearance', a); }}>
                  {a === 'LIGHT' ? 'Light' : 'Dark'}
                </button>
              ))}
            </div>
          </div>
          <label className="settings-row">
            <span className="settings-label">Text size</span>
            <select defaultValue="" onChange={(e) => e.target.value && command('dockside.setTextSize', e.target.value)}>
              <option value="" disabled>Choose…</option>
              {caps.textSizes.map((t) => <option key={t.id} value={t.id}>{t.label}</option>)}
            </select>
          </label>
          {caps.platform === 'ios' && <label className="settings-check">
            <input type="checkbox" checked={contrast} onChange={(e) => { setContrast(e.target.checked); command('dockside.toggleIncreaseContrast', e.target.checked); }} />
            Increase contrast
          </label>}
          <label className="settings-check">
            <input type="checkbox" checked={cleanBar} onChange={(e) => { setCleanBar(e.target.checked); command('dockside.toggleCleanStatusBar', e.target.checked); }} />
            Clean status bar (9:41, full battery)
          </label>
        </fieldset>
      )}
      {full && (
        <fieldset>
          <legend>Locale and location</legend>
          <form className="settings-row" onSubmit={(e) => { e.preventDefault(); command('dockside.setLocale', locale.trim()); }}>
            <span className="settings-label">Language</span>
            <input className="settings-input" value={locale} spellCheck={false} aria-label="Language" onChange={(e) => setLocale(e.target.value)} />
            <button type="submit">Apply</button>
            <button type="button" className="secondary" title="Follow the system language again" onClick={() => command('dockside.resetLocale')}>Reset</button>
          </form>
          <label className="settings-row">
            <span className="settings-label">Location</span>
            <select defaultValue="" onChange={(e) => {
              const p = caps.locationPresets.find((l) => l.name === e.target.value);
              if (p) command('dockside.setLocation', p.latitude, p.longitude);
              else if (e.target.value === 'custom') command('dockside.setLocation');
            }}>
              <option value="" disabled>Choose…</option>
              {caps.locationPresets.map((l) => <option key={l.name} value={l.name}>{l.name}</option>)}
              <option value="custom">Custom…</option>
            </select>
          </label>
        </fieldset>
      )}
      {full && (
        <fieldset>
          <legend>Permissions</legend>
          <div className="settings-row">
            <select value={permission} aria-label="Permission" onChange={(e) => setPermission(e.target.value)}>
              {caps.permissions.map((p) => <option key={p.id} value={p.id}>{p.label}</option>)}
            </select>
            <button onClick={() => command('dockside.setPermission', permission, 'GRANT')}>Grant</button>
            <button className="secondary" onClick={() => command('dockside.setPermission', permission, 'REVOKE')}>Revoke</button>
            <button className="secondary" title="The app asks again" onClick={() => command('dockside.setPermission', permission, 'RESET')}>Reset</button>
          </div>
        </fieldset>
      )}
      {full && !caps.androidPhone && (
        <fieldset>
          <legend>{caps.biometricName}</legend>
          <div className="settings-row wrap">
            <button className="secondary" onClick={() => command('dockside.biometrics', 'enroll')}>Enroll</button>
            <button className="secondary" onClick={() => command('dockside.biometrics', 'unenroll')}>Unenroll</button>
            <button className="secondary" onClick={() => command('dockside.biometrics', 'match')}>Matching scan</button>
            <button className="secondary" onClick={() => command('dockside.biometrics', 'fail')}>Failing scan</button>
          </div>
        </fieldset>
      )}
      <fieldset>
        <legend>{full ? 'Clipboard and links' : 'Links'}</legend>
        {full && (
          <div className="settings-row">
            <button className="secondary" onClick={() => command('dockside.sendClipboardToDevice')}>Send clipboard to device</button>
            <button className="secondary" onClick={() => command('dockside.sendFilesToDevice')}>Send files to device…</button>
          </div>
        )}
        <form className="settings-row" onSubmit={(e) => { e.preventDefault(); openUrl(); }}>
          <input className="settings-input grow" value={url} spellCheck={false} placeholder="https://… or expoapp://explore"
            aria-label="URL to open" onChange={(e) => setUrl(e.target.value)} />
          <button type="submit" disabled={!url.trim()}>Open</button>
        </form>
      </fieldset>
    </div>
  );
}
