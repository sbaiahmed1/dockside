import { describe, expect, it } from 'vitest';
import { areaDetails, areaLabel, clockText, grown, points, small, speedLabel, SPEEDS } from '../../src/animation/speeds';
import type { TouchAreaItem } from '../../src/protocol/generated';

const area = (over: Partial<TouchAreaItem> = {}): TouchAreaItem => ({
  id: 1,
  frame: { x: 0.1, y: 0.1, width: 0.2, height: 0.05 },
  hit: { x: 0.1, y: 0.1, width: 0.2, height: 0.05 },
  kind: 'Pressable',
  gestureHandler: false,
  enabled: true,
  name: 'Pressable',
  width: 80,
  height: 40,
  hitWidth: 80,
  hitHeight: 40,
  ...over,
});

describe('animation speeds', () => {
  it('labels the speeds as the plugin does', () => {
    expect(SPEEDS.map(speedLabel)).toEqual(['1×', '½×', '¼×', '⅒×']);
    expect(speedLabel(0.3)).toBe('0.3×');
    expect(points(44.02)).toBe('44');
    expect(points(43.5)).toBe('43.5');
  });

  it('says how the clock runs', () => {
    expect(clockText(undefined)).toBe('Animations run at normal speed.');
    expect(clockText({ speed: 1, paused: false, frames: 0 })).toBe('Animations run at normal speed.');
    expect(clockText({ speed: 0.25, paused: false, frames: 0 })).toBe('Animations run at ¼×.');
    expect(clockText({ speed: 0.5, paused: true, frames: 3 })).toBe('Paused at ½×. Next Frame moves the animations on.');
    expect(clockText({ speed: 1, paused: false, frames: 0, error: 'This app does not use Reanimated.' })).toBe('This app does not use Reanimated.');
  });
});

describe('touch areas', () => {
  it('describes a plain area by its size', () => {
    expect(grown(area())).toBe(false);
    expect(areaDetails(area())).toEqual(['80 × 40']);
    expect(areaLabel(area(), 44)).toBe('Pressable  80×40');
    expect(small(area(), 44)).toBe(true);
  });

  it('adds the hitSlop area, the name and disabled', () => {
    const a = area({ name: 'Buy', hit: { x: 0.08, y: 0.08, width: 0.24, height: 0.09 }, hitWidth: 96, hitHeight: 56, enabled: false, kind: 'Tap' });
    expect(grown(a)).toBe(true);
    expect(small(a, 48)).toBe(false);
    expect(areaDetails(a)).toEqual(['Buy', '80 × 40', 'touch area 96 × 56', 'disabled']);
    expect(areaLabel(a, 48)).toBe('Tap (off)');
  });
});
