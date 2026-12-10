import { describe, expect, it } from 'vitest';
import {
  buildLine, DEFAULT_PROFILES, initialState, profileChoices, publishedLine, shortDate, startedLine, summaryOf, updateLine,
} from '../../src/eas/eas';

describe('EAS rows', () => {
  it('a build reads as the plugin shows it', () => {
    expect(buildLine({ id: 'b1', platform: 'ios', status: 'finished', profile: 'development', appVersion: '1.0.0', createdAt: '2026-12-01T10:00:00.000Z' }))
      .toBe('ios development · finished · 1.0.0 · 2026-12-01 10:00');
  });

  it('a build without profile, version or date keeps only what it has', () => {
    expect(buildLine({ id: 'b2', platform: 'android', status: 'in_queue' })).toBe('android · in_queue');
  });

  it('an update names its branch, message, platforms and runtime', () => {
    expect(updateLine({ id: 'u1', branch: 'preview', message: 'Fix', platform: 'android, ios', runtimeVersion: '1.0.0', createdAt: '2026-12-02T08:30:00Z' }))
      .toBe('preview · Fix · android, ios · runtime 1.0.0 · 2026-12-02 08:30');
    expect(updateLine({ id: 'u2' })).toBe('');
  });

  it('dates are cut to the minute', () => {
    expect(shortDate('2026-12-01T10:00:59.123Z')).toBe('2026-12-01 10:00');
    expect(shortDate(undefined)).toBe('');
  });
});

describe('EAS status lines', () => {
  it('counts after a refresh, singular and plural', () => {
    expect(summaryOf('jane', 1, 0)).toBe('Logged in as jane · 1 build · 0 updates');
    expect(summaryOf('jane', 3, 1)).toBe('Logged in as jane · 3 builds · 1 update');
  });

  it('started builds by platform and short id', () => {
    expect(startedLine([{ id: '1a2b3c4d5e6f', platform: 'ios', status: 'new' }, { id: '5e6f7a8b9c', platform: 'android', status: 'new' }]))
      .toBe('Started: ios 1a2b3c4d, android 5e6f7a8b');
  });

  it('published updates', () => {
    expect(publishedLine(2, 'preview')).toBe('Published 2 updates to preview.');
    expect(publishedLine(1, 'main')).toBe('Published 1 update to main.');
  });

  it('starts empty, asking for a refresh', () => {
    const s = initialState();
    expect(s.builds).toEqual([]);
    expect(s.notLoggedIn).toBe(false);
    expect(s.status).toMatch(/^Refresh/);
  });
});

describe('Start Build profiles', () => {
  it('offers eas.json profiles, else the usual three', () => {
    expect(profileChoices(['dev', 'store'])).toEqual(['dev', 'store']);
    expect(profileChoices([])).toEqual(DEFAULT_PROFILES);
    expect(DEFAULT_PROFILES).toEqual(['development', 'preview', 'production']);
  });
});
