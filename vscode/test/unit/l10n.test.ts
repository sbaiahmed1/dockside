import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { describe, expect, it } from 'vitest';
import { hardcodedTexts, LIBRARIES, usesI18n } from '../../src/l10n/hardcodedText';
import { cellOf, editing, languagesOf, onScreenStatus, rowsOf, scanStatus, screenKey, toFix } from '../../src/l10n/l10n';
import type { L10nCatalog } from '../../src/protocol/generated';

const root = path.resolve(__dirname, '../..');

// The cases of plugin/src/test/kotlin/dev/dockside/ide/l10n/HardcodedTextInspectionTest.kt.
const screen = `import { Text, View } from 'react-native';
IMPORT
export function Screen({ t }: { t: (k: string) => string }) {
  return (
    <View>
      <Text>{t('greeting')}</Text>
      <Text>Settings</Text>
      <Text>42</Text>
    </View>
  );
}`;
const noPackage = () => false;

describe('the "Not translated" diagnostic', () => {
  it('knows the libraries the plugin knows', () => {
    const kotlin = fs.readFileSync(path.join(root, '../plugin/src/main/kotlin/dev/dockside/ide/l10n/HardcodedTextInspection.kt'), 'utf8');
    const list = /val LIBRARIES = listOf\(([^)]*)\)/.exec(kotlin)![1];
    expect([...list.matchAll(/"([^"]+)"/g)].map((m) => m[1])).toEqual(LIBRARIES);
  });

  it('reports text in translated files', () => {
    const text = screen.replace('IMPORT', "import { useTranslation } from 'react-i18next';");
    const found = hardcodedTexts('/p/Screen.tsx', text, noPackage);
    expect(found).toHaveLength(1);
    expect(found[0].message).toContain('"Settings"');
    expect(text.slice(found[0].start, found[0].end)).toBe('Settings');
  });

  it('ignores apps without translations', () => {
    expect(hardcodedTexts('/p/Screen.tsx', screen.replace('IMPORT', ''), noPackage)).toEqual([]);
  });

  it('finds the library in package.json', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'i18n'));
    try {
      fs.mkdirSync(path.join(dir, 'src'));
      fs.writeFileSync(path.join(dir, 'package.json'), '{"dependencies": {"i18next": "24.0.0"}}');
      expect(usesI18n(path.join(dir, 'src/Screen.tsx'))).toBe(true);
      expect(hardcodedTexts(path.join(dir, 'src/Screen.tsx'), screen.replace('IMPORT', ''))).toHaveLength(1);
      fs.writeFileSync(path.join(dir, 'package.json'), '{"dependencies": {"react-native": "0.88.1"}}');
      expect(usesI18n(path.join(dir, 'src/Screen.tsx'))).toBe(false);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('follows a renamed Text, and leaves other components and files without react-native alone', () => {
    const renamed = `import { Text as Label, View } from 'react-native';\nimport i18n from 'i18n-js';\nexport const A = () => <View><Label>Bonjour</Label><Text>Other</Text></View>;`;
    expect(hardcodedTexts('/p/A.tsx', renamed, noPackage).map((h) => h.message)).toEqual([expect.stringContaining('"Bonjour"')]);
    expect(hardcodedTexts('/p/B.tsx', `import i18n from 'i18n-js';\nexport const B = () => <Text>Hello</Text>;`, noPackage)).toEqual([]);
  });
});

function catalog(): L10nCatalog {
  const entry = (value: string, line: number, kind = 'text') => ({ value, kind, start: line * 10, end: line * 10 + value.length, line });
  return {
    id: 'json:src/lab/i18n',
    name: 'lab  (src/lab/i18n)',
    format: 'json',
    formatLabel: 'JSON',
    source: 'en',
    keys: ['lab.title', 'lab.greeting', 'lab.save', 'lab.legacy'],
    languages: [
      { code: 'en', file: '/p/en.json', line: 2, untranslatable: [], entries: { 'lab.title': entry('Translations', 3), 'lab.greeting': entry('Hello, {{name}}!', 4), 'lab.save': entry('Save', 5), 'lab.legacy': entry('Old text', 6) } },
      { code: 'fr', file: '/p/fr.json', line: 2, untranslatable: [], entries: { 'lab.title': entry('Traductions', 3), 'lab.greeting': entry('Bonjour, {{nom}} !', 4) } },
      { code: 'de', file: '/p/de.json', line: 2, untranslatable: [], entries: { 'lab.title': entry('Übersetzungen', 3), 'lab.greeting': entry('Hallo, {{name}}!', 4), 'lab.save': entry('Save', 5), 'lab.legacy': entry('', 6) } },
    ],
    problems: {
      'lab.greeting': { fr: { problem: 'placeholders', label: 'Placeholders differ', detail: '{{nom}} here, {{name}} in en' } },
      'lab.save': { fr: { problem: 'missing', label: 'Missing' }, de: { problem: 'same', label: 'Same as the source' } },
      'lab.legacy': { fr: { problem: 'missing', label: 'Missing' }, de: { problem: 'empty', label: 'Empty' } },
    },
    unused: ['lab.legacy'],
  };
}

describe('the Translations table', () => {
  it('filters as the plugin does', () => {
    const c = catalog();
    const keys = (f: Parameters<typeof rowsOf>[1], q = '', screen = new Set<string>()) => rowsOf([c], f, q, screen).map((r) => r.key);
    expect(keys('all')).toEqual(c.keys);
    // "Same as the source" alone is not to fix; an unused key is.
    expect(keys('problems')).toEqual(['lab.greeting', 'lab.save', 'lab.legacy']);
    expect(keys('missing')).toEqual(['lab.save', 'lab.legacy']);
    expect(keys('empty')).toEqual(['lab.legacy']);
    expect(keys('same')).toEqual(['lab.save']);
    expect(keys('placeholders')).toEqual(['lab.greeting']);
    expect(keys('unused')).toEqual(['lab.legacy']);
    expect(keys('screen', '', new Set([screenKey(c.id, 'lab.title')]))).toEqual(['lab.title']);
    expect(keys('all', 'bonjour')).toEqual(['lab.greeting']);
    expect(keys('all', 'TITLE')).toEqual(['lab.title']);
    expect(toFix(c)).toBe(5);
  });

  it('puts each source language first, and marks the cells', () => {
    expect(languagesOf([catalog()])).toEqual(['en', 'fr', 'de']);
    const c = catalog();
    expect(cellOf(c, 'fr', 'lab.save')).toMatchObject({ text: 'missing', mark: 'error' });
    expect(cellOf(c, 'de', 'lab.legacy')).toMatchObject({ text: 'empty', mark: 'error' });
    expect(cellOf(c, 'de', 'lab.save')).toMatchObject({ text: 'Save', mark: 'warning' });
    expect(cellOf(c, 'fr', 'lab.greeting').mark).toBe('placeholders');
    expect(cellOf(c, 'fr', 'lab.greeting').title).toBe('Placeholders differ: {{nom}} here, {{name}} in en\nBonjour, {{nom}} !\nfr.json:4');
    expect(cellOf(c, 'en', 'lab.title')).toEqual({ text: 'Translations', title: 'Translations\nen.json:3' });
    expect(cellOf(c, 'ja', 'lab.title')).toMatchObject({ text: '—', mark: 'none' });
  });

  it('edits text as written, and a missing value of code from the source code', () => {
    const c = catalog();
    expect(editing(c, 'fr', 'lab.title')).toEqual({ text: 'Traductions', raw: false });
    expect(editing(c, 'fr', 'lab.save')).toEqual({ text: '', raw: false });
    const code: L10nCatalog = { ...c, format: 'code', languages: c.languages.map((l) => l.code === 'en' ? { ...l, entries: { ...l.entries, 'lab.save': { ...l.entries['lab.save'], value: '(n) => `Save ${n}`', kind: 'code' } } } : l) };
    expect(editing(code, 'fr', 'lab.save')).toEqual({ text: '(n) => `Save ${n}`', raw: true });
  });

  it('writes the status lines', () => {
    expect(scanStatus({ root: null, millis: 0, catalogs: [] })).toBe('No React Native app in this project.');
    expect(scanStatus({ root: '/p', millis: 12, catalogs: [catalog()] })).toBe('1 catalog(s), 4 keys, read in 12 ms. Double-click a value to edit it; Enter writes it to the file.');
    expect(onScreenStatus(4, [{ language: 'en' }, { language: 'en' }, { language: 'fr' }], ['Written in the code']))
      .toBe('4 key(s) on the screen (matched in en 2, fr 1); 1 text(s) in no catalog (written in the code?): "Written in the code"');
    expect(onScreenStatus(0, [], [])).toBe('0 key(s) on the screen.');
  });
});
