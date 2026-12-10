import { describe, expect, it } from 'vitest';
import { dataProblem, presetName, removePreset, sentStatus, upsertPreset } from '../../src/push/push';

describe('push presets', () => {
  const a = { name: 'A', kind: 'push', title: 'a' };
  const b = { name: 'B', kind: 'link', url: 'x://b' };

  it('saves a new preset at the end and replaces one with the same name in place', () => {
    expect(upsertPreset([a], b)).toEqual([a, b]);
    const a2 = { ...a, title: 'changed' };
    expect(upsertPreset([a, b], a2)).toEqual([a2, b]);
  });

  it('deletes by name', () => {
    expect(removePreset([a, b], 'A')).toEqual([b]);
    expect(removePreset([a, b], 'C')).toEqual([a, b]);
  });

  it("names a preset after its title, else its link, when the name is blank", () => {
    expect(presetName({ name: ' ', kind: 'push', title: 'Order shipped' })).toBe('Order shipped');
    expect(presetName({ name: '', kind: 'link', url: 'x://y' })).toBe('x://y');
  });
});

describe('push data', () => {
  it('accepts a JSON object or nothing', () => {
    expect(dataProblem('{"orderId": "42"}')).toBeUndefined();
    expect(dataProblem('  ')).toBeUndefined();
  });

  it('refuses anything else', () => {
    expect(dataProblem('[1]')).toBe('The data is not a JSON object');
    expect(dataProblem('null')).toBe('The data is not a JSON object');
    expect(dataProblem('{orderId: 42}')).toMatch(/^The data is not valid JSON/);
  });

  it('words the status line as the plugin does', () => {
    expect(sentStatus({ ok: true, how: 'APNs payload sent with simctl push' })).toBe('Sent: APNs payload sent with simctl push');
    expect(sentStatus({ ok: false, how: 'No device selected' })).toBe('Not sent: No device selected');
  });
});
