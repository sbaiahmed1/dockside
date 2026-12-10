import * as fs from 'node:fs';
import * as path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { ReleaseFinding } from '../../src/protocol/generated';
import { areasOf, isImage, whereOf } from '../../src/release/checks';
import type { AppSizeReport } from '../../src/protocol/generated';
import { buildDate, buildPath, formatDelta, formatShare, formatSize, rowsOf, sizesLine } from '../../src/release/size';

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

describe('app size', () => {
  const report: AppSizeReport = {
    path: '/p/android/app/build/outputs/apk/release/app-release.apk', kind: 'apk', kindLabel: 'APK',
    compressed: 2_000_000, raw: 3_000_000, download: 1_500_000,
    categories: [
      { name: 'Native libraries (arm64-v8a)', compressed: 1_200_000, raw: 2_000_000, items: [{ path: 'lib/arm64-v8a/libhermes.so', compressed: 1_200_000, raw: 2_000_000 }] },
      { name: 'Assets', compressed: 800_000, raw: 1_000_000, items: [{ path: 'assets/a.png', compressed: 500_000, raw: 500_000 }], more: { count: 250, compressed: 300_000, raw: 500_000 } },
    ],
    notes: [], facts: [{ name: 'ABIs', value: 'arm64-v8a' }],
  };

  it('formats sizes as core AppSize.format does', () => {
    expect([900, 1_234, 4_560_000, 1_230_000_000].map(formatSize)).toEqual(['900 B', '1 KB', '4.6 MB', '1.23 GB']);
    expect(formatDelta(1_200_000)).toBe('+1.2 MB');
    expect(formatDelta(-300_000)).toBe('−300 KB');
    expect(formatShare(0.4)).toBe('40.0%');
  });

  it('gives each category its share, its change and a row for the files past the first 200', () => {
    const rows = rowsOf(report, { file: '/p/old.apk', time: 1, compressed: 1_800_000, raw: 0, categories: { 'Native libraries (arm64-v8a)': 1_000_000 } });
    expect(rows.map((r) => [r.name, r.share, r.delta])).toEqual([['Native libraries (arm64-v8a)', 0.6, 200_000], ['Assets', 0.4, 800_000]]);
    expect(rows[1].items.map((i) => i.name)).toEqual(['assets/a.png', '250 more…']);
    expect(rowsOf(report)[0].delta).toBeUndefined();
  });

  it('writes the header line with the download and the change since the previous build', () => {
    expect(sizesLine(report)).toBe('2.0 MB compressed · 3.0 MB uncompressed · about 1.5 MB downloaded');
    expect(sizesLine(report, { file: '/p/old.apk', time: 1, compressed: 2_100_000, raw: 0, categories: {} }))
      .toBe('2.0 MB compressed · 3.0 MB uncompressed · about 1.5 MB downloaded · −100 KB since old.apk');
  });

  it('shows a recent build relative to the project, else under ~', () => {
    expect(buildPath({ path: '/p/android/a.apk', kind: 'apk', modified: 0 }, '/p', '/Users/me')).toBe('android/a.apk');
    expect(buildPath({ path: '/Users/me/Library/X.xcarchive', kind: 'xcarchive', modified: 0 }, '/p', '/Users/me')).toBe('~/Library/X.xcarchive');
    expect(buildPath({ path: '/other/a.apk', kind: 'apk', modified: 0 }, '/p', '/Users/me')).toBe('/other/a.apk');
    expect(buildDate(new Date(2026, 11, 9, 14, 5).getTime())).toBe('9 Dec 14:05');
  });
});
