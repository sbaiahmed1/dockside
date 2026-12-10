import { describe, expect, it } from 'vitest';
import {
  doctorLine, planNote, planTitle, recommendedOf, targetDetail, targetName, targetsLine, upgradeBusy, upgradeLine,
  versionsLine, withOutput,
} from '../../src/health/health';

const t58 = { version: '58.0.26', series: '58', recommended: true, latest: false, reactNative: '0.88.1' };
const t59 = { version: '59.0.3', series: '59', recommended: false, latest: true };

describe('health lines', () => {
  it('versions, or why there are none', () => {
    expect(versionsLine({ expo: '57.0.3', reactNative: '0.84.0' })).toBe('Expo SDK 57.0.3  ·  React Native 0.84.0');
    expect(versionsLine({ reactNative: '0.84.0' })).toBe('React Native 0.84.0');
    expect(versionsLine(undefined)).toBe('No React Native app found in this project.');
  });

  it('Expo Doctor', () => {
    expect(doctorLine({ state: 'running' })).toBe('Running…');
    expect(doctorLine({ state: 'notExpo' })).toBe('This is not an Expo project.');
    expect(doctorLine({ state: 'done', passed: true, summary: '20/20 checks passed' })).toBe('20/20 checks passed');
    expect(doctorLine({ state: 'done', passed: false })).toBe('Issues found');
    expect(doctorLine({ state: 'idle' })).toBe('');
  });

  it('targets, Expo or React Native', () => {
    expect(targetName(t58, true)).toBe('SDK 58');
    expect(targetName({ ...t58, series: '0.83' }, false)).toBe('React Native 0.83');
    expect(targetDetail(t58)).toBe('58.0.26  ·  React Native 0.88.1');
    expect(targetDetail(t59)).toBe('59.0.3');
    expect(targetsLine({ state: 'loaded', expo: true, current: '57.0.3', targets: [t58, t59] })).toBe('2 newer than Expo SDK 57.0.3:');
    expect(targetsLine({ state: 'loaded', expo: false, current: '0.84.0', targets: [] })).toBe('React Native 0.84.0 is the newest release.');
    expect(targetsLine({ state: 'failed', message: 'No network' })).toBe('No network');
    expect(recommendedOf({ state: 'loaded', targets: [t59, t58] })).toBe('58.0.26');
    expect(recommendedOf({ state: 'idle' })).toBeUndefined();
  });

  it('the plan and the upgrade', () => {
    const ready = { state: 'ready', target: '58.0.26', expo: true, plan: { target: '58.0.26', notes: 'https://expo.dev/changelog/sdk-58', changes: [{ name: 'expo', from: '~57.0.3', to: '~58.0.26' }] } };
    expect(planTitle(ready)).toBe('Upgrading to 58.0.26: 1 change in package.json');
    expect(planNote(ready)).toBe('Then npm install and npx expo install --fix run here; the next Run rebuilds the app.');
    expect(planNote({ ...ready, expo: false, plan: { ...ready.plan, nativeDiffUrl: 'https://x/0.84..0.88.diff' } }))
      .toBe('Then npm install run here; the next Run rebuilds the app. The ios and android folders are kept by hand: apply React Native’s template changes to them too.');
    expect(upgradeLine({ state: 'planning', target: '58.0.26' })).toBe('Working out the changes for 58.0.26…');
    expect(upgradeLine({ state: 'installed', target: '58.0.26', ok: true })).toMatch(/^Upgraded to 58.0.26/);
    expect(upgradeLine({ state: 'installed', target: '58.0.26', ok: false })).toMatch(/^The install failed/);
    expect(upgradeLine({ state: 'none' })).toBe('');
    expect(upgradeBusy({ state: 'installing' })).toBe(true);
    expect(upgradeBusy(ready)).toBe(false);
  });

  it('install output is appended, or replaced on reset, and capped', () => {
    expect(withOutput('a', { text: 'b' })).toBe('ab');
    expect(withOutput('a', { text: 'b', reset: true })).toBe('b');
    expect(withOutput('abc', { text: 'de' }, 3)).toBe('cde');
  });
});
