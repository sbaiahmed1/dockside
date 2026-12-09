import { describe, expect, it } from 'vitest';
import {
  CHARTS, fading, FADE_MS, growthText, heldBy, keptBy, legend, mergePoints, mergeSlow, polyline, reasonsText, rendersText, SHOWN, slowSite,
  slowText, startupText, topOf, trend,
} from '../../src/perf/charts';
import type { PerfPointInfo } from '../../src/protocol/generated';

const point = (time: number, p: Partial<PerfPointInfo> = {}): PerfPointInfo => ({ time, ...p });

describe('performance charts', () => {
  it('scales frame rate and CPU to fixed tops, the others to 1.2 × the largest value shown', () => {
    const [frames, longest, cpu, memory] = CHARTS;
    const shown = [point(1, { jsFps: 30, longestFrameMs: 120, jank: 0.5, memoryMb: 200, heapMb: 40, cpu: 250 })];
    expect(topOf(frames, shown)).toBe(60);
    expect(topOf(cpu, shown)).toBe(100);
    expect(topOf(longest, shown)).toBeCloseTo(144);
    expect(topOf(memory, shown)).toBeCloseTo(240);
    expect(topOf(memory, [point(1)])).toBe(1.2);
    expect(topOf(longest, [point(1, { longestFrameMs: 0.1 })])).toBe(1);
  });

  it('draws a series over the last two minutes, clamped, joined over missing values', () => {
    const shown = [point(1, { jsFps: 60 }), point(2, { jsFps: 30 }), point(3), point(4, { jsFps: 90 })];
    expect(polyline(shown, CHARTS[0].series, 60, SHOWN - 1, 100)).toEqual([{ x: 0, y: 0 }, { x: 1, y: 50 }, { x: 3, y: 0 }]);
  });

  it('labels each series with its last value', () => {
    expect(legend(CHARTS[1], point(1, { longestFrameMs: 118.6, jank: 0.25 }))).toEqual({ first: 'Longest JS frame ms 119', second: 'Janky UI frames % 25' });
    expect(legend(CHARTS[2], undefined)).toEqual({ first: 'CPU % (app process) –', second: undefined });
  });

  it('appends new points, keeps 600, and starts again after a Clear', () => {
    const many = Array.from({ length: 599 }, (_, i) => point(i));
    const merged = mergePoints(many, { points: [point(1000), point(1001)], reset: false });
    expect(merged).toHaveLength(600);
    expect(merged[599].time).toBe(1001);
    expect(mergePoints(many, { points: [], reset: true })).toEqual([]);
    expect(mergeSlow([{ time: 1, ms: 20, components: [] }], { commits: [{ time: 2, ms: 30, components: [] }], reset: false })).toHaveLength(2);
  });
});

describe('performance lists', () => {
  it('words a slow commit and opens its slowest component that has a site', () => {
    const time = new Date(2026, 11, 9, 10, 42, 7).getTime();
    const commit = { time, ms: 120.4, components: [{ id: 1, name: 'SlowList', ms: 118.2 }, { id: 2, name: 'Row', ms: 1, site: { stack: 'x' } }] };
    expect(slowText(commit)).toBe('10:42:07  120 ms  SlowList 118.2 ms  ·  Row 1.0 ms');
    expect(slowSite(commit)?.name).toBe('Row');
  });

  it('words a profiled component with its reasons, most frequent first', () => {
    const c = { id: 1, name: 'Label', renders: 4, totalMs: 3.44, maxMs: 1.2, reasons: { mount: 1, 'props: style (new object, same value)': 3 } };
    expect(rendersText(c)).toBe('4 renders · 3.4 ms (max 1.2)');
    expect(reasonsText(c.reasons)).toBe('props: style (new object, same value) ×3, mount ×1');
  });

  it('words heap growth with what holds it and the function that keeps it', () => {
    const g = { group: 'LeakedItem', count: 1500, bytes: 48_000, path: ['listeners', 'Array', 'closure'], site: { file: '/app/src/app/dev-lab.tsx', line: 88, column: 5 } };
    expect(growthText(g)).toBe('+1500 objects · 46 KB');
    expect(heldBy(g)).toBe('held by: listeners → Array → closure');
    expect(keptBy(g)).toBe('kept by the function at dev-lab.tsx:88');
    expect(heldBy({ group: 'x', count: 1, bytes: 1 })).toBeUndefined();
  });

  it('splits a launch in parts and warns over 20% slower than before', () => {
    const run = { time: new Date(2026, 0, 1, 9, 0, 0).getTime(), device: 'iPhone 17', nativeMs: 500, bundleMs: 200, screenMs: 500, totalMs: 1200 };
    expect(startupText(run)).toEqual({
      title: '09:00:00 iPhone 17: 1200 ms to the first screen',
      parts: 'native start 500 ms · runtime and bundle load 200 ms · app code to first screen 500 ms',
    });
    expect(startupText({ ...run, nativeMs: undefined, totalMs: undefined }).parts).toContain('native start –');
    expect(trend(1.35)).toEqual({ text: '⚠ 35% slower than before', warn: true });
    expect(trend(0.7)).toEqual({ text: '30% faster than before', warn: false });
    expect(trend(1.1)).toBeUndefined();
    expect(trend(null)).toBeUndefined();
  });

  it('fades re-render outlines out over 900 ms', () => {
    const o = { x: 0, y: 0, width: 1, height: 1, name: 'Counter', count: 2, at: 1000 };
    expect(fading([o], 1000)[0].opacity).toBe(1);
    expect(fading([o], 1000 + FADE_MS / 2)[0].opacity).toBeCloseTo(0.5);
    expect(fading([o], 1000 + FADE_MS)).toEqual([]);
  });
});
