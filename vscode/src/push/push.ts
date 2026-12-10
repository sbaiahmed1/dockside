// Push & Links helpers without VS Code (docs/vscode/ship/push-and-links.md): presets saved by name, the data checked
// as a JSON object before Send, and the status line of the plugin's PushPanel.
import type { PushPreset, PushSent } from '../protocol/generated';

/** Saves [preset] in place of the one with its name, else at the end. */
export function upsertPreset(presets: PushPreset[], preset: PushPreset): PushPreset[] {
  const i = presets.findIndex((p) => p.name === preset.name);
  return i < 0 ? [...presets, preset] : presets.map((p, j) => (j === i ? preset : p));
}

export function removePreset(presets: PushPreset[], name: string): PushPreset[] {
  return presets.filter((p) => p.name !== name);
}

/** What is wrong with the data, or undefined when it is a JSON object (blank counts as {}). */
export function dataProblem(data: string): string | undefined {
  if (!data.trim()) return undefined;
  try {
    const v: unknown = JSON.parse(data);
    return v !== null && typeof v === 'object' && !Array.isArray(v) ? undefined : 'The data is not a JSON object';
  } catch (e) {
    return `The data is not valid JSON: ${(e as Error).message}`;
  }
}

/** The preset's name, as the plugin names it when the field is blank. */
export function presetName(p: PushPreset): string {
  return p.name.trim() || (p.title ?? '').trim() || (p.url ?? '').trim();
}

export function sentStatus(sent: PushSent): string {
  return (sent.ok ? 'Sent: ' : 'Not sent: ') + sent.how;
}
