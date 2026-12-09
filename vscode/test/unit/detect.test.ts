import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { detectApp } from '../../src/project/detect';

const made: string[] = [];
function tree(files: Record<string, string>): string {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-detect-'));
  made.push(root);
  for (const [file, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
    fs.writeFileSync(path.join(root, file), text);
  }
  return root;
}
const rn = (extra: Record<string, string> = {}) => JSON.stringify({ dependencies: { 'react-native': '0.81.0', ...extra } });

afterEach(() => made.splice(0).forEach((d) => fs.rmSync(d, { recursive: true, force: true })));

describe('detectApp', () => {
  it('finds an app at the root', () => {
    const root = tree({ 'package.json': rn({ expo: '~54.0.0', 'expo-dev-client': '6.0.0' }), 'ios/Podfile': '' });
    expect(detectApp(root)).toMatchObject({ root, kind: 'expo', expoVersion: '~54.0.0', hasIosDir: true, hasAndroidDir: false, devClient: true });
  });

  it('finds an app one or two levels down, in name order, skipping node_modules and hidden folders', () => {
    const root = tree({
      'package.json': '{"name":"monorepo"}',
      'node_modules/a/package.json': rn(),
      '.hidden/package.json': rn(),
      'apps/web/package.json': '{"dependencies":{"react":"19"}}',
      'apps/mobile/package.json': rn(),
      'packages/zz/package.json': rn(),
    });
    expect(detectApp(root)?.root).toBe(path.join(root, 'apps', 'mobile'));
  });

  it('honours the configured folder, and finds nothing without react-native', () => {
    const root = tree({ 'a/package.json': rn(), 'b/package.json': rn({ 'react-native': '0.80.0' }), 'c/d/e/package.json': rn() });
    expect(detectApp(root, 'b')?.reactNativeVersion).toBe('0.80.0');
    expect(detectApp(root, 'missing')).toBeUndefined();
    expect(detectApp(tree({ 'package.json': '{"dependencies":{"react":"19"}}' }))).toBeUndefined();
    expect(detectApp(tree({ 'x/y/z/package.json': rn() }))).toBeUndefined();
  });

  it('finds the example app of this repository', () => {
    expect(detectApp(path.resolve(__dirname, '../../../examples'))?.root).toBe(path.resolve(__dirname, '../../../examples/expo-app'));
  });
});
