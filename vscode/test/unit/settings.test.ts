import * as fs from 'node:fs';
import * as path from 'node:path';
import { describe, expect, it } from 'vitest';
import { appRootProblem, settingsAction } from '../../src/settings/rules';

const root = path.resolve(__dirname, '../..');
const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'));
const properties: Record<string, unknown> = pkg.contributes.configuration.properties;

/** core's ProjectSettings fields, read from its source. */
function projectSettingsFields(): string[] {
  const source = fs.readFileSync(path.join(root, '../core/src/main/kotlin/dev/dockside/core/settings/ProjectSettings.kt'), 'utf8');
  return [...source.matchAll(/^\s+var (\w+):/gm)].map((m) => m[1]);
}

// docs/vscode/foundations/settings.md: each field is a VS Code setting, or listed under "Not settings".
const AS_SETTING: Record<string, string> = {
  appRoot: 'dockside.app.root',
  buildMode: 'dockside.build.mode',
  metroPort: 'dockside.metro.port',
  useFingerprintCache: 'dockside.build.fingerprintCache',
  customIosBuild: 'dockside.build.iosCommand',
  customAndroidBuild: 'dockside.build.androidCommand',
  customFingerprint: 'dockside.build.fingerprintCommand',
  metroEnv: 'dockside.metro.env',
  autoAttachDebugger: 'dockside.debugger.autoAttach',
  showTouchesInRecordings: 'dockside.recording.showTouches',
  shortenStillParts: 'dockside.recording.shortenStillParts',
};
const NOT_SETTINGS = new Set([
  'autoMetroPort', // remembered by the daemon (core's Remembered)
  'flavor', // remembered by the daemon, chosen in the status bar
  'settingsVersion', // the JetBrains workspace file's format
]);

describe('the settings schema', () => {
  it('has a setting, or a reason not to, for every field of the project settings', () => {
    const fields = projectSettingsFields();
    expect(fields.length).toBeGreaterThan(5);
    for (const field of fields) {
      if (NOT_SETTINGS.has(field)) continue;
      expect(AS_SETTING[field], `ProjectSettings.${field} is neither a setting nor listed as not one`).toBeDefined();
      expect(properties[AS_SETTING[field]], `${AS_SETTING[field]} is not in package.json`).toBeDefined();
    }
  });

  it('gives every setting a scope and a description', () => {
    for (const [key, value] of Object.entries(properties) as [string, Record<string, unknown>][]) {
      expect(value.scope, key).toBeDefined();
      expect(value.description ?? value.markdownDescription, key).toBeTruthy();
    }
  });
});

describe('settingsAction', () => {
  const changed = (...keys: string[]) => (section: string) => keys.some((k) => k === section || k.startsWith(`${section}.`));

  it('sends project settings to the running daemon', () => {
    expect(settingsAction(changed('dockside.metro.port'))).toBe('update');
    expect(settingsAction(changed('dockside.build.mode', 'dockside.node.path'))).toBe('update');
  });

  it('restarts the daemon for its own launch settings, and reloads for another app folder', () => {
    expect(settingsAction(changed('dockside.daemon.jvmArgs'))).toBe('restart');
    expect(settingsAction(changed('dockside.app.root', 'dockside.daemon.path'))).toBe('reload');
  });

  it('ignores other extensions', () => {
    expect(settingsAction(changed('editor.fontSize'))).toBeUndefined();
  });
});

describe('appRootProblem', () => {
  it('names a configured folder without an app', () => {
    expect(appRootProblem('mobile', false)).toContain('"mobile"');
    expect(appRootProblem('mobile', true)).toBeUndefined();
    expect(appRootProblem('  ', false)).toBeUndefined();
  });
});
