// The Accessibility tab's texts and the device view's colour vision (the plugin's AccessibilityPanel and ColorVisionTest).
import { describe, expect, it } from 'vitest';
import type { A11yIssueItem, A11yResult } from '../../src/protocol/generated';
import { nativeTitle, readerTitle, shownIssues, summary, where } from '../../webview/a11y/summary';
import { cssFilter, matrixValues, pixel } from '../../webview/device/colorVision';

const issue = (index: number, severity: string, extra: Partial<A11yIssueItem> = {}): A11yIssueItem => ({
  index, rule: 'missing-label', severity, title: 'Missing name', message: 'No name', component: 'IconButton', element: 'Pressable',
  reference: 'EN 11.4.1.2.1 · WCAG 4.1.2', standard: 'Name, role, value', ...extra,
});

const result: A11yResult = {
  issues: [issue(0, 'error'), issue(1, 'warning'), issue(2, 'warning'), issue(3, 'info')],
  focus: [{ index: 0, order: 1, announcement: 'Save, button', component: 'Toolbar', element: 'Pressable' }],
  native: [{ role: 'Button', text: 'Save', status: 'In the React model' }, { role: 'Tab', text: 'Home', status: 'Native only' },
    { role: 'button', text: 'Skip', status: 'Expected, not exposed' }],
  nativeOnly: 1,
  checked: 42,
  platform: 'ios',
  screenReader: 'VoiceOver',
  full: false,
};

describe('the Accessibility tab', () => {
  it('sums up one screen, with the baseline', () => {
    expect(summary(result)).toBe('42 elements checked: 1 errors, 2 warnings, 1 suggestions. VoiceOver focus modelled (1 stops). '
      + 'Checked against EN 301 549 (V3.2.1, WCAG 2.1 AA; V4.1.1 target size). Double-click an issue to open its code.');
    expect(summary({ ...result, issues: [], comparison: { savedAt: '2026-12-09T10:31:12Z', new: 0, fixed: 3, open: 0 } }))
      .toMatch(/^No issues found in 42 elements on screen\. Since the baseline \(2026-12-09 10:31\): 0 new, 3 fixed, 0 still open\. VoiceOver/);
  });

  it('sums up every screen, with those skipped', () => {
    const all = { ...result, screens: [{ screen: '/', audited: true, issues: 4 }, { screen: '/[id]', audited: false, note: 'Needs parameters' }] };
    expect(summary(all)).toBe('1 of 2 screens audited: 1 errors, 2 warnings, 1 suggestions. Not audited: /[id] (Needs parameters)');
  });

  it('filters by severity and titles the tabs', () => {
    expect(shownIssues(result, ['warning']).map((i) => i.index)).toEqual([0, 3]);
    expect(readerTitle(result)).toBe('VoiceOver (1 stops)');
    expect(nativeTitle(result)).toBe('Native tree (2, 1 native only)');
    expect(nativeTitle({ ...result, native: undefined })).toBe('Native tree (unavailable)');
    expect(where(issue(0, 'error', { screen: '/explore' }))).toBe('/explore  ›  IconButton  ·  Pressable');
  });
});

describe('colour vision', () => {
  it('greyscale leaves no colour, and red and green look alike without green cones', () => {
    for (const rgb of [0xff0000, 0x00ff00, 0x3366cc]) {
      const g = pixel(rgb, 'greyscale');
      expect((g >> 16) & 255).toBe((g >> 8) & 255);
      expect((g >> 8) & 255).toBe(g & 255);
    }
    const red = pixel(0xcc3333, 'deuteranopia');
    const green = pixel(0x669933, 'deuteranopia');
    const distance = (a: number, b: number) => Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)) + Math.abs(((a >> 8) & 255) - ((b >> 8) & 255));
    expect(distance(red, green)).toBeLessThan(distance(0xcc3333, 0x669933));
    expect(pixel(0x123456, 'normal')).toBe(0x123456);
  });

  it('is an SVG matrix, or a blur for low vision', () => {
    expect(matrixValues('greyscale')!.split(' ')).toHaveLength(20);
    expect(cssFilter('protanopia', 300)).toBe('url(#dockside-vision-protanopia)');
    expect(cssFilter('lowVision', 320)).toBe('blur(2px)');
    expect(cssFilter('normal', 320)).toBeUndefined();
  });
});
