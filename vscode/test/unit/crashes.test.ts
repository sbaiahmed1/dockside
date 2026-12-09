import { describe, expect, it } from 'vitest';
import { crashTime, frameKind, keepSelection } from '../../webview/crashes/format';
import type { CrashSummary } from '../../src/protocol/generated';

const crash = (id: string): CrashSummary => ({ id, time: '2026-12-09T11:48:04+01:00', platform: 'ios', title: 'SIGSEGV', frames: [] });

describe('crashes', () => {
  it('shows the time as the plugin does, and keeps text it cannot read', () => {
    expect(crashTime('2026-12-09T11:48:04+01:00')).toMatch(/^\d{1,2} Dec \d\d:\d\d:04$/);
    expect(crashTime('soon')).toBe('soon');
  });

  it('tells project links, the app’s frames and the rest apart', () => {
    expect(frameKind({ text: 'a', file: '/app/ios/AppDelegate.mm', line: 3, ours: true })).toBe('link');
    expect(frameKind({ text: 'expoapp  main', ours: true })).toBe('ours');
    expect(frameKind({ text: 'libsystem_c.dylib  abort', ours: false })).toBe('other');
  });

  it('keeps the crash shown, else shows the newest', () => {
    const list = [crash('b'), crash('a')];
    expect(keepSelection(list, 'a')).toBe('a');
    expect(keepSelection(list, 'gone')).toBe('b');
    expect(keepSelection([], 'a')).toBeUndefined();
  });
});
