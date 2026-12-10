import { describe, expect, it } from 'vitest';
import { tourMessage, tourQuestion } from '../../src/preview/tour';

describe('screen tour texts', () => {
  it('asks with the routes and those left out', () => {
    const q = tourQuestion({ routes: ['/', '/explore'], skipped: ['/shop/[id]'] }, 'save');
    expect(q).toContain('visits 2 routes in light and dark mode and keeps the pictures as the new baseline');
    expect(q).toContain('left out (they take parameters): /shop/[id]');
    expect(tourQuestion({ routes: ['/'], skipped: [] }, 'compare')).toContain('visits 1 route in light and dark mode and compares each screen with the baseline.');
  });

  it("says the daemon's status line, or that it stopped", () => {
    expect(tourMessage({ results: [], stopped: true, kind: 'screens' })).toBe("Stopped. The device's settings were put back.");
    expect(tourMessage({ results: [], kind: 'screens', note: 'Saved 12 pictures of 6 routes in /x' })).toBe('Saved 12 pictures of 6 routes in /x');
    expect(tourMessage({ results: [
      { preview: '/ · light', changedShare: 0, changed: false },
      { preview: '/explore · dark', changedShare: 0.0035, changed: true },
    ], kind: 'screens' })).toBe('1 of 2 screens changed');
  });
});
