// Finds the React Native app in a workspace folder, by the rules of core's RnProjectDetector
// (core/src/main/kotlin/dev/dockside/project/RnProject.kt). The daemon stays the reference; this copy only decides
// whether to activate and what the context keys say.
import * as fs from 'node:fs';
import * as path from 'node:path';

export interface DetectedApp {
  root: string;
  kind: 'expo' | 'reactNativeCli';
  reactNativeVersion: string;
  expoVersion?: string;
  hasIosDir: boolean;
  hasAndroidDir: boolean;
  devClient: boolean;
}

const SKIP = new Set(['node_modules', '.git', 'ios', 'android', 'build', '.idea']);

/** The app in [base]: the configured folder if any, else [base], a child, or a grandchild (sorted by name). */
export function detectApp(base: string, configuredRoot = ''): DetectedApp | undefined {
  if (configuredRoot.trim()) return inspect(path.resolve(base, configuredRoot.trim()));
  for (const dir of candidates(base)) {
    const app = inspect(dir);
    if (app) return app;
  }
  return undefined;
}

export function* candidates(base: string): Generator<string> {
  yield base;
  const children = subfolders(base);
  yield* children;
  for (const child of children) yield* subfolders(child);
}

function subfolders(dir: string): string[] {
  let entries: fs.Dirent[];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return [];
  }
  return entries
    .filter((e) => e.isDirectory() && !SKIP.has(e.name) && !e.name.startsWith('.'))
    .map((e) => e.name)
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
    .map((name) => path.join(dir, name));
}

export function inspect(dir: string): DetectedApp | undefined {
  let pkg: Record<string, unknown>;
  try {
    pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
  } catch {
    return undefined;
  }
  const deps = ['dependencies', 'devDependencies']
    .map((k) => pkg[k])
    .filter((d): d is Record<string, unknown> => typeof d === 'object' && d !== null);
  const version = (name: string) => deps.map((d) => d[name]).find((v): v is string => typeof v === 'string');
  const rn = version('react-native');
  if (!rn) return undefined;
  const expo = version('expo');
  const isDir = (name: string) => {
    try {
      return fs.statSync(path.join(dir, name)).isDirectory();
    } catch {
      return false;
    }
  };
  return {
    root: dir,
    kind: expo ? 'expo' : 'reactNativeCli',
    reactNativeVersion: rn,
    expoVersion: expo,
    hasIosDir: isDir('ios'),
    hasAndroidDir: isDir('android'),
    devClient: version('expo-dev-client') !== undefined,
  };
}
