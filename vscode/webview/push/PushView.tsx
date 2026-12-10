// The Ship → Push & Links tab (docs/vscode/ship/push-and-links.md; the plugin's PushPanel): presets, and a form that
// sends a notification or opens a deep link on the selected device. The extension sends (it asks to allow
// notifications when iOS refused) and confirms deleting; the daemon keeps the presets for the project.
import { useCallback, useEffect, useState } from 'react';
import { dataProblem, presetName, removePreset, upsertPreset } from '../../src/push/push';
import type { PushPreset } from '../../src/protocol/generated';
import { onRaw, request, requestRaw } from '../bus';
import { Icon } from '../Toolbar';

const EMPTY: PushPreset = { name: '', kind: 'push', title: '', body: '', data: '{}', url: '' };

export function PushView({ active }: { active: boolean }) {
  const [presets, setPresets] = useState<PushPreset[]>([]);
  const [scheme, setScheme] = useState<string>();
  const [selected, setSelected] = useState<string>();
  const [form, setForm] = useState<PushPreset>(EMPTY);
  const [status, setStatus] = useState('');
  const [busy, setBusy] = useState(false);

  const load = useCallback(() => {
    request('push.presets', {}).then((r) => { setPresets(r.presets); setScheme(r.scheme ?? undefined); }, (e: Error) => setStatus(e.message));
  }, []);
  useEffect(() => { if (active) load(); }, [active, load]);
  useEffect(() => onRaw('view/pushStatus', (p) => setStatus((p as { text: string }).text)), []);

  const set = (patch: Partial<PushPreset>) => setForm((f) => ({ ...f, ...patch }));
  const pick = (p: PushPreset) => { setSelected(p.name); setForm({ ...EMPTY, ...p }); };
  const save = async (next: PushPreset[]) => {
    try {
      await request('push.savePresets', { presets: next });
      setPresets(next);
    } catch (e) {
      setStatus((e as Error).message);
    }
  };

  const link = form.kind === 'link';
  const problem = link ? undefined : dataProblem(form.data ?? '');
  const send = async () => {
    setBusy(true);
    setStatus(link ? `Opening ${form.url}…` : 'Sending…');
    try {
      setStatus(((await requestRaw('view.pushSend', form)) as { status: string }).status);
    } catch (e) {
      setStatus((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const saveCurrent = () => {
    const p = { ...form, name: presetName(form) };
    if (!p.name) { setStatus('Name the preset.'); return; }
    setForm(p);
    setSelected(p.name);
    void save(upsertPreset(presets, p));
  };
  const deleteSelected = async () => {
    if (!selected) return;
    if (!((await requestRaw('view.pushConfirmDelete', { name: selected })) as { ok: boolean }).ok) return;
    setSelected(undefined);
    void save(removePreset(presets, selected));
  };

  return (
    <div className="push">
      <div className="push-status" role="status">{status}</div>
      <ul className="push-presets" role="listbox" aria-label="Presets">
        {presets.map((p) => (
          <li key={p.name} role="option" aria-selected={p.name === selected} className={p.name === selected ? 'selected' : ''}
            onClick={() => pick(p)}>
            <Icon name={p.kind === 'link' ? 'link' : 'bell'} /> {p.name}
          </li>
        ))}
      </ul>
      <div className="network-form push-form" role="form" aria-label="Notification or link">
        <label>Kind
          <select value={form.kind} onChange={(e) => set({ kind: e.target.value })}>
            <option value="push">push</option>
            <option value="link">link</option>
          </select>
        </label>
        <label>Name<input value={form.name} onChange={(e) => set({ name: e.target.value })} /></label>
        {link ? (
          <label>Link<input value={form.url ?? ''} placeholder={`${scheme ?? 'myapp'}://path`} onChange={(e) => set({ url: e.target.value })} /></label>
        ) : (
          <>
            <label>Title<input value={form.title ?? ''} onChange={(e) => set({ title: e.target.value })} /></label>
            <label>Body<input value={form.body ?? ''} onChange={(e) => set({ body: e.target.value })} /></label>
            <label>Data (JSON)<textarea rows={4} value={form.data ?? ''} spellCheck={false} onChange={(e) => set({ data: e.target.value })} /></label>
            {problem && <div className="error-text" role="alert">{problem}</div>}
          </>
        )}
        <div className="form-buttons">
          <button onClick={() => void send()} disabled={busy || !!problem}>Send</button>
          <button className="secondary" onClick={saveCurrent}>Save Preset</button>
          <button className="secondary" onClick={() => void deleteSelected()} disabled={!selected}>Delete Preset</button>
          {busy && <Icon name="loading" spin />}
        </div>
      </div>
    </div>
  );
}
