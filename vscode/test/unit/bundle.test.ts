import { describe, expect, it } from 'vitest';
import { formatBundleSize, formatShare, layout, projectFile, summaryOf, warningsOf } from '../../src/bundle/bundle';

describe('bundle analysis', () => {
  it('formats sizes as the plugin does (binary units, whole KB)', () => {
    expect(formatBundleSize(2_516_582)).toBe('2.4 MB');
    expect(formatBundleSize(640_000)).toBe('625 KB');
    expect(formatBundleSize(1_000)).toBe('0 KB');
    expect(formatShare(25, 200)).toBe('12.5%');
  });

  it('writes the status line and the warnings', () => {
    expect(summaryOf({ url: 'u', totalBytes: 2_516_582, unmappedBytes: 12_288, packages: [] })).toBe('2.4 MB minified · 0 packages · 12 KB not mapped to a source');
    expect(warningsOf({ name: 'moment', bytes: 1, fileCount: 1, files: [], copies: 2, advice: 'Use dayjs.' }))
      .toEqual(['Use dayjs.', '2 copies installed: deduplicate (npm dedupe, or align versions).']);
    expect(warningsOf({ name: 'react', bytes: 1, fileCount: 1, files: [] })).toEqual([]);
  });

  it('lays rectangles out with areas in proportion to the bytes, inside the bounds, without overlap', () => {
    const values = [625, 300, 200, 120, 80, 40, 20, 10, 5];
    const bounds = { x: 0, y: 0, width: 400, height: 220 };
    const rects = layout(values, bounds);
    const total = values.reduce((a, b) => a + b, 0);
    rects.forEach((r, i) => {
      expect(r.width * r.height).toBeCloseTo((values[i] / total) * 400 * 220, 3);
      expect(r.x).toBeGreaterThanOrEqual(-1e-9);
      expect(r.y).toBeGreaterThanOrEqual(-1e-9);
      expect(r.x + r.width).toBeLessThanOrEqual(400 + 1e-6);
      expect(r.y + r.height).toBeLessThanOrEqual(220 + 1e-6);
    });
    for (let i = 0; i < rects.length; i++) {
      for (let j = i + 1; j < rects.length; j++) {
        const a = rects[i];
        const b = rects[j];
        const overlap = Math.max(0, Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x)) * Math.max(0, Math.min(a.y + a.height, b.y + b.height) - Math.max(a.y, b.y));
        expect(overlap).toBeLessThan(1e-6);
      }
    }
    // The largest is the first rectangle, along the left of a wide box.
    expect(rects[0]).toMatchObject({ x: 0, y: 0 });
    expect(layout([], bounds)).toEqual([]);
    expect(layout([1, 2], { x: 0, y: 0, width: 0, height: 100 }).every((r) => r.width === 0)).toBe(true);
  });

  it('opens only the project\'s own files', () => {
    expect(projectFile('src/app/dev-lab.tsx', '/p/app')).toBe('/p/app/src/app/dev-lab.tsx');
    expect(projectFile('/p/app/src/a.ts', '/p/app')).toBe('/p/app/src/a.ts');
    expect(projectFile('/elsewhere/a.ts', '/p/app')).toBeUndefined();
    expect(projectFile('node_modules/react/index.js', '/p/app')).toBeUndefined();
    expect(projectFile('\u0000polyfill', '/p/app')).toBeUndefined();
    expect(projectFile('src/a.ts', undefined)).toBeUndefined();
  });
});
