// A small i18next-style catalog for Dockside's Translations view: nested keys and {{placeholders}}.
// The French and German files have problems on purpose (a missing key, a renamed placeholder, an
// untranslated value), and lab.legacy is used nowhere.
import { getLocales } from 'expo-localization';

import de from './locales/de.json';
import en from './locales/en.json';
import fr from './locales/fr.json';

type Tree = { [key: string]: string | Tree };
const catalogs: Record<string, Tree> = { en, fr, de };

function lookup(tree: Tree, key: string): string | undefined {
  let node: string | Tree | undefined = tree;
  for (const part of key.split('.')) node = typeof node === 'object' ? node[part] : undefined;
  return typeof node === 'string' ? node : undefined;
}

function language(): string {
  try {
    return getLocales()[0]?.languageCode ?? 'en';
  } catch {
    return 'en';
  }
}

/** The text of [key] in the device's language (English when missing), with {{name}} placeholders filled. */
export function t(key: string, values: Record<string, string | number> = {}): string {
  const text = lookup(catalogs[language()] ?? en, key) ?? lookup(en, key) ?? key;
  return text.replace(/\{\{\s*(\w+)\s*\}\}/g, (_, name: string) => String(values[name] ?? ''));
}
