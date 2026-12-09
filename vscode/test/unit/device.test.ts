import { describe, expect, it } from 'vitest';
import { mirrorCandidates } from '../../src/device/rules';
import type { Device } from '../../src/protocol/generated';

const device = (id: string, platform: Device['platform'], running: boolean): Device => ({ id, name: id, platform, osVersion: '1', running });

describe('mirrorCandidates', () => {
  const selected = device('a', 'ios', true);
  const devices = [selected, device('b', 'ios', true), device('c', 'ios', false), device('d', 'android', false), device('e', 'android', true)];

  it('offers running devices and devices of the other platform, not the selected one', () => {
    expect(mirrorCandidates(devices, selected).map((d) => d.id)).toEqual(['b', 'd', 'e']);
  });

  it('offers nothing when the selected device is the only one', () => {
    expect(mirrorCandidates([selected], selected)).toEqual([]);
  });
});
