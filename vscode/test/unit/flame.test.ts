import { describe, expect, it } from 'vitest';
import type { CpuFrameInfo, CpuProfileView } from '../../src/protocol/generated';
import { barAt, childrenOf, functionTimes, layout, pathFrom, rowsOf, statusText, tooltip, whereOf, zoomOnClick } from '../../src/perf/flame';

const frame = (name: string, file = '', kind = 'other', library?: string): CpuFrameInfo => ({
  name, label: name || '(anonymous)', file, line: 12, column: 4, kind, library, where: file ? `${file.split('/').pop()}:12` : '',
});

// (root) 100 ms: (idle) 60, App 40 → [List 30 → Row 20, Header 10].
const profile: CpuProfileView = {
  durationMs: 100,
  busyMs: 40,
  file: '/tmp/p.cpuprofile',
  frames: [frame('(root)', '', 'engine'), frame('App', '/app/src/App.tsx', 'ours'), frame('List', '/app/node_modules/react-native/List.js', 'react-native', 'react-native'),
    frame('Row', '/app/src/Row.tsx', 'ours'), frame('Header', 'http://localhost:8081/index.bundle'), frame('(idle)', '', 'engine')],
  nodes: [
    { frame: 0, parent: -1, selfMs: 0, totalMs: 100 },
    { frame: 1, parent: 0, selfMs: 0, totalMs: 40 },
    { frame: 2, parent: 1, selfMs: 10, totalMs: 30 },
    { frame: 3, parent: 2, selfMs: 20, totalMs: 20 },
    { frame: 4, parent: 1, selfMs: 10, totalMs: 10 },
    { frame: 5, parent: 0, selfMs: 60, totalMs: 60 },
  ],
  functions: [{ frame: 3, selfMs: 20, totalMs: 20 }],
  busy: [],
};
const children = childrenOf(profile);

describe('the flame graph', () => {
  it('builds the tree from the flattened nodes', () => {
    expect(children).toEqual([[1, 5], [2, 4], [3], [], [], []]);
  });

  it('draws only the work under the root, each bar as wide as its share', () => {
    const bars = layout(profile, children, [0], 400);
    const byNode = Object.fromEntries(bars.map((b) => [b.node, b]));
    expect(byNode[5]).toBeUndefined();
    expect(byNode[1]).toMatchObject({ x: 0, width: 400, row: 1 });
    expect(byNode[2]).toMatchObject({ x: 0, width: 300, row: 2 });
    expect(byNode[4]).toMatchObject({ x: 300, width: 100, row: 2 });
    expect(byNode[3]).toMatchObject({ x: 0, width: 200, row: 3 });
    expect(rowsOf(children, [0])).toBe(4);
  });

  it('zooms into a bar with its callers faded above, and back out from one of them', () => {
    expect(pathFrom(children, 0, 3)).toEqual([1, 2, 3]);
    const zoom = zoomOnClick([0], children, 2);
    expect(zoom).toEqual([0, 1, 2]);
    const bars = layout(profile, children, zoom, 400);
    expect(bars.filter((b) => b.faded).map((b) => b.node)).toEqual([0, 1]);
    expect(bars.find((b) => b.node === 2)).toMatchObject({ x: 0, width: 400, row: 2, faded: false });
    expect(bars.find((b) => b.node === 3)).toMatchObject({ width: (400 * 20) / 30, row: 3 });
    expect(zoomOnClick(zoom, children, 1)).toEqual([0, 1]);
    expect(rowsOf(children, zoom)).toBe(4);
  });

  it('finds the bar under the pointer', () => {
    const bars = layout(profile, children, [0], 400);
    expect(barAt(bars, 18, 350, 2 * 18 + 5)?.node).toBe(4);
    expect(barAt(bars, 18, 100, 3 * 18 + 5)?.node).toBe(3);
    expect(barAt(bars, 18, 300, 3 * 18 + 5)).toBeUndefined();
  });

  it('leaves out bars under a pixel', () => {
    expect(layout(profile, children, [0], 3).some((b) => b.node === 4)).toBe(false);
  });
});

describe('the texts', () => {
  it('say where a function is', () => {
    expect(whereOf(profile.frames[0])).toBe('Hermes');
    expect(whereOf(profile.frames[4])).toBe('bundle line 12');
    expect(whereOf(profile.frames[2])).toBe('react-native · List.js:12');
    expect(whereOf(profile.frames[3])).toBe('Row.tsx:12');
  });

  it('give times and shares', () => {
    expect(functionTimes(profile.functions[0], 100)).toBe('20.0 ms self (20%) · 20.0 ms total');
    expect(tooltip(profile, 3)).toBe('Row\n/app/src/Row.tsx:12\ntotal 20.0 ms (20.0%) · self 20.0 ms\nDouble-click to open');
    expect(tooltip(profile, 4)).not.toContain('Double-click');
  });

  it('tell the state', () => {
    expect(statusText({ recording: true }, profile)).toBe('Profiling… use the app, then press Stop CPU Profile.');
    expect(statusText({ recording: false, error: 'The app is not connected. Run it first.' }, undefined)).toBe('The app is not connected. Run it first.');
    expect(statusText({ recording: false }, profile)).toBe('0.1 s profiled, JS thread busy 40%. Click a bar to zoom in, double-click to open the code.');
  });
});
