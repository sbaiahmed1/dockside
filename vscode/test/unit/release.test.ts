import * as fs from 'node:fs';
import * as path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { ReleaseFinding } from '../../src/protocol/generated';
import { areasOf, isImage, whereOf } from '../../src/release/checks';

const f = (severity: ReleaseFinding['severity'], area: string, title = area, extra: Partial<ReleaseFinding> = {}): ReleaseFinding =>
  ({ severity, area, platform: 'ios', title, ...extra });

describe('store check areas', () => {
  const findings = [
    f('ok', 'Privacy manifest', 'UserDefaults declared'),
    f('warning', 'Versions', 'Info.plist 1.0.0 against 1.0'),
    f('ok', 'Icons'),
    f('error', 'Permission texts', 'No camera text'),
    f('info', 'Permission texts', 'Expo default text'),
    f('ok', 'Permission texts', 'Location text'),
  ];

  it('puts the worst area first, then by name, and opens the ones with something to fix', () => {
    const areas = areasOf(findings, true);
    expect(areas.map((a) => a.name)).toEqual(['Permission texts', 'Versions', 'Icons', 'Privacy manifest']);
    expect(areas.map((a) => a.worst)).toEqual(['error', 'warning', 'ok', 'ok']);
    expect(areas.map((a) => a.open)).toEqual([true, true, false, false]);
    expect(areas.map((a) => a.count)).toEqual(['1 to fix', '1 to fix', '1 passed', '1 passed']);
  });

  it('keeps the daemon order of findings inside an area', () => {
    expect(areasOf(findings, true)[0].findings.map((x) => x.title)).toEqual(['No camera text', 'Expo default text', 'Location text']);
  });

  it('hides passed checks, and areas left empty, when asked', () => {
    const areas = areasOf(findings, false);
    expect(areas.map((a) => a.name)).toEqual(['Permission texts', 'Versions']);
    expect(areas[0].findings.map((x) => x.severity)).toEqual(['error', 'info']);
  });

  it('counts the passed checks of an area with only notes and passes', () => {
    expect(areasOf([f('info', 'Project'), f('ok', 'Project')], true)[0]).toMatchObject({ worst: 'info', count: '2 passed', open: false });
  });
});

describe('finding locations', () => {
  it('names the file and its line when known', () => {
    expect(whereOf(f('error', 'A', 'a', { file: '/app/ios/Shop/Info.plist', line: 12 }))).toBe('Info.plist:12');
    expect(whereOf(f('error', 'A', 'a', { file: 'C:\\app\\app.json', line: 0 }))).toBe('app.json');
    expect(whereOf(f('error', 'A'))).toBeUndefined();
  });

  it('opens images in the image preview', () => {
    expect(isImage('/app/assets/icon.PNG')).toBe(true);
    expect(isImage('/app/android/app/src/main/AndroidManifest.xml')).toBe(false);
  });
});

describe('checks kinds', () => {
  it('names a contributed command and its own daemon methods per kind', async () => {
    const { CHECKS } = await import('../../src/release/checks');
    const pkg = JSON.parse(fs.readFileSync(path.join(__dirname, '..', '..', 'package.json'), 'utf8'));
    const commands = new Set(pkg.contributes.commands.map((c: { command: string }) => c.command));
    for (const spec of Object.values(CHECKS)) {
      expect(commands.has(spec.command)).toBe(true);
      expect(spec.run.startsWith('release.')).toBe(true);
      expect(spec.event).toBe(spec.run.replace('.', '/'));
    }
    expect(new Set(Object.values(CHECKS).map((s) => s.tab)).size).toBe(2);
  });
});
