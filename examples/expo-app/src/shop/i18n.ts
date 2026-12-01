// The shop's texts in English, French and German (src/shop/locales), for Dockside's Translations
// view. German is missing "cart.empty" on purpose, and "tour.subtitle" is left in English.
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

export function language(): string {
  try {
    return getLocales()[0]?.languageCode ?? 'en';
  } catch {
    return 'en';
  }
}

/** The text of [key] in the device's language (English when missing), with {{name}} filled. */
export function t(key: string, values: Record<string, string | number> = {}): string {
  const text = lookup(catalogs[language()] ?? en, key) ?? lookup(en, key) ?? key;
  return text.replace(/\{\{\s*(\w+)\s*\}\}/g, (_, name: string) => String(values[name] ?? ''));
}

/** A price in the chosen currency, written the device's way (1,99 € in France, €1.99 in the UK). */
export function money(amount: number, currency: 'EUR' | 'USD') {
  const value = currency === 'USD' ? amount * 1.08 : amount;
  try {
    return new Intl.NumberFormat(getLocales()[0]?.languageTag ?? 'en', { style: 'currency', currency }).format(value);
  } catch {
    return `${currency} ${value.toFixed(2)}`;
  }
}
