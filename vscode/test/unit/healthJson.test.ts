import { describe, expect, it } from 'vitest';
import { applied, fixFor, issueSpan } from '../../src/health/healthJson';
import type { HealthIssue } from '../../src/protocol/generated';

const issue = (kind: string, key: string, expected?: string): HealthIssue => ({ kind, file: '/app/x.json', key, message: 'm', expected });

const pkg = `{
  "name": "app",
  "dependencies": {
    "expo": "~58.0.26",
    "expo-video": "~57.0.0"
  },
  "devDependencies": {
    "expo-dev-client": "~1.0.0"
  }
}
`;

const app = `{
  "expo": {
    "name": "app",
    "plugins": [
      "expo-router",
      ["expo-missing-thing", { "x": 1 }]
    ]
  }
}
`;

const at = (text: string, span?: { offset: number; length: number }) => (span ? text.slice(span.offset, span.offset + span.length) : undefined);

describe('health issue spans', () => {
  it('underlines the version string, in either section', () => {
    expect(at(pkg, issueSpan(pkg, issue('version', 'expo-video')))).toBe('"~57.0.0"');
    expect(at(pkg, issueSpan(pkg, issue('version', 'expo-dev-client')))).toBe('"~1.0.0"');
    expect(issueSpan(pkg, issue('version', 'absent'))).toBeUndefined();
  });

  it('underlines a missing plugin, also as ["name", options]', () => {
    expect(at(app, issueSpan(app, issue('pluginMissing', 'expo-missing-thing')))).toBe('"expo-missing-thing"');
    expect(at(app, issueSpan(app, issue('pluginMissing', 'expo-router')))).toBe('"expo-router"');
  });

  it('underlines the "plugins" key, else "expo", for a plugin not listed', () => {
    expect(at(app, issueSpan(app, issue('pluginNotListed', 'expo-camera')))).toBe('"plugins"');
    const noPlugins = '{\n  "expo": {\n    "name": "app"\n  }\n}\n';
    expect(at(noPlugins, issueSpan(noPlugins, issue('pluginNotListed', 'expo-camera')))).toBe('"expo"');
  });
});

describe('health quick fixes', () => {
  it('sets the version the SDK expects, nothing else', () => {
    const fix = fixFor(pkg, issue('version', 'expo-video', '~58.0.14'))!;
    expect(fix.title).toBe('Change to ~58.0.14');
    expect(applied(pkg, fix)).toBe(pkg.replace('"~57.0.0"', '"~58.0.14"'));
  });

  it('removes a plugin entry with its comma, options and all', () => {
    const fix = fixFor(app, issue('pluginMissing', 'expo-missing-thing'))!;
    expect(fix.title).toBe('Remove expo-missing-thing from plugins');
    expect(JSON.parse(applied(app, fix)).expo.plugins).toEqual(['expo-router']);
    const first = fixFor(app, issue('pluginMissing', 'expo-router'))!;
    expect(JSON.parse(applied(app, first)).expo.plugins).toEqual([['expo-missing-thing', { x: 1 }]]);
  });

  it('adds a plugin at the end of "plugins", or creates the array', () => {
    const fix = fixFor(app, issue('pluginNotListed', 'expo-camera'))!;
    expect(fix.title).toBe('Add expo-camera to plugins');
    const after = applied(app, fix);
    expect(JSON.parse(after).expo.plugins).toEqual(['expo-router', ['expo-missing-thing', { x: 1 }], 'expo-camera']);
    expect(after).toContain('\n      "expo-camera"\n');
    const bare = '{\n  "name": "app"\n}\n';
    expect(JSON.parse(applied(bare, fixFor(bare, issue('pluginNotListed', 'expo-camera'))!))).toEqual({ name: 'app', plugins: ['expo-camera'] });
    const noPlugins = '{\n  "expo": {\n    "name": "app"\n  }\n}\n';
    expect(JSON.parse(applied(noPlugins, fixFor(noPlugins, issue('pluginNotListed', 'expo-camera'))!)).expo.plugins).toEqual(['expo-camera']);
  });

  it('gives no fix for text that does not parse or an issue it cannot place', () => {
    expect(fixFor('', issue('version', 'x', '1'))).toBeUndefined();
    expect(fixFor(pkg, issue('version', 'expo-video'))).toBeUndefined();
    expect(fixFor(app, issue('pluginMissing', 'nope'))).toBeUndefined();
  });
});
