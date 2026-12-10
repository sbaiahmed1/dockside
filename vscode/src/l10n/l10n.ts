// The Localization tab's logic without VS Code (docs/vscode/ship/translations.md; the plugin's LocalizationPanel and
// TranslationsView): the language list, the table's filters, rows and columns, and the state the extension posts to
// the page. The problems themselves come from the daemon, computed by core's Translations.problem.
import type { L10nCatalog, L10nEntry, L10nScan } from '../protocol/generated';

/** The languages offered (any tag can be typed), as in the plugin. */
export const LANGUAGES = ['fr-FR', 'de-DE', 'es-ES', 'it-IT', 'pt-BR', 'ar-SA', 'he-IL', 'ja-JP', 'zh-CN', 'ru-RU'];

export type Filter = 'all' | 'problems' | 'missing' | 'empty' | 'same' | 'placeholders' | 'unused' | 'screen';

export const FILTERS: { id: Filter; label: string }[] = [
  { id: 'all', label: 'All keys' },
  { id: 'problems', label: 'Keys to fix' },
  { id: 'missing', label: 'Missing' },
  { id: 'empty', label: 'Empty' },
  { id: 'same', label: 'Same as the source' },
  { id: 'placeholders', label: 'Placeholders differ' },
  { id: 'unused', label: 'Unused keys' },
  { id: 'screen', label: 'On the screen' },
];

/** A line of the Screen tab's results; [file]/[line] (1-based): where it comes from, when known. */
export interface L10nResult {
  text: string;
  file?: string;
  line?: number;
}

/** The Screen tab: the last action's status and results; [pseudo]: pseudo-localized text left on. */
export interface L10nScreenState {
  busy: boolean;
  status: string;
  results: L10nResult[];
  pseudo: boolean;
}

/** The Translations tab: the last scan; [onScreen]: the keys ("catalogId\0key") the device showed and the texts in no catalog. */
export interface L10nTranslationsState {
  busy: boolean;
  status: string;
  scan?: L10nScan;
  onScreen?: { keys: string[]; notFound: string[] };
}

export interface L10nState {
  screen: L10nScreenState;
  translations: L10nTranslationsState;
}

export const SCREEN_HINT = 'Checks the screen shown on the device.';
export const TRANSLATIONS_HINT = 'Reads the app\'s translation files: JSON (i18next…), catalogs in TypeScript, iOS .strings and Android strings.xml.';
export const NO_CATALOGS = 'No translation files found: JSON files named by language (locales/fr.json, locales/fr/common.json), objects keyed by language in code ({ en: {…}, fr: {…} }), .lproj/*.strings or values-*/strings.xml.';

export function initialState(): L10nState {
  return { screen: { busy: false, status: SCREEN_HINT, results: [], pseudo: false }, translations: { busy: false, status: TRANSLATIONS_HINT } };
}

export function screenKey(catalogId: string, key: string): string {
  return `${catalogId}\u0000${key}`;
}

/** What a scan says in the status line. */
export function scanStatus(scan: L10nScan): string {
  if (!scan.root) return 'No React Native app in this project.';
  if (!scan.catalogs.length) return NO_CATALOGS;
  const keys = scan.catalogs.reduce((n, c) => n + c.keys.length, 0);
  return `${scan.catalogs.length} catalog(s), ${keys} keys, read in ${scan.millis} ms. Double-click a value to edit it; Enter writes it to the file.`;
}

/** The catalog's name without its folder ("lab  (src/lab/i18n)" → "lab"). */
export function shortName(c: L10nCatalog): string {
  return c.name.split('  (')[0];
}

/** The "N to fix" of a catalog: problems other than "same as the source", and unused keys. */
export function toFix(c: L10nCatalog): number {
  let n = c.unused.length;
  for (const byLanguage of Object.values(c.problems)) for (const p of Object.values(byLanguage)) if (p.problem !== 'same') n++;
  return n;
}

/** The columns: each catalog's source language first, then the others in the order they come. */
export function languagesOf(catalogs: L10nCatalog[]): string[] {
  const out: string[] = [];
  for (const c of catalogs) if (!out.includes(c.source)) out.push(c.source);
  for (const c of catalogs) for (const l of c.languages) if (!out.includes(l.code)) out.push(l.code);
  return out;
}

export interface Row {
  catalog: L10nCatalog;
  key: string;
}

/** The table's rows for [catalogs], filtered by [filter] and a text in the key or any value. */
export function rowsOf(catalogs: L10nCatalog[], filter: Filter, query: string, onScreen: Set<string> = new Set()): Row[] {
  const q = query.trim().toLowerCase();
  const rows: Row[] = [];
  for (const catalog of catalogs) {
    const unused = new Set(catalog.unused);
    for (const key of catalog.keys) {
      const problems = Object.values(catalog.problems[key] ?? {}).map((p) => p.problem);
      const keep = filter === 'all' ? true
        : filter === 'problems' ? problems.some((p) => p !== 'same') || unused.has(key)
        : filter === 'missing' ? problems.includes('missing') || problems.includes('notInSource')
        : filter === 'unused' ? unused.has(key)
        : filter === 'screen' ? onScreen.has(screenKey(catalog.id, key))
        : problems.includes(filter);
      if (!keep) continue;
      if (q && !key.toLowerCase().includes(q) && !catalog.languages.some((l) => l.entries[key]?.value.toLowerCase().includes(q))) continue;
      rows.push({ catalog, key });
    }
  }
  return rows;
}

export function entryOf(c: L10nCatalog, code: string, key: string): L10nEntry | undefined {
  return c.languages.find((l) => l.code === code)?.entries[key];
}

/**
 * The text a cell's editor starts with: the value as written (the code, for a function), or the source's code for a
 * missing value of a code catalog; and whether what is typed is written as code.
 */
export function editing(c: L10nCatalog, code: string, key: string): { text: string; raw: boolean } {
  const entry = entryOf(c, code, key);
  const source = entryOf(c, c.source, key);
  const start = entry ?? (source?.kind === 'code' ? source : undefined);
  const raw = c.format === 'code' && (entry ? entry.kind === 'code' : source?.kind === 'code');
  return { text: start?.value ?? '', raw };
}

/** How a cell shows: its text and the mark (missing, empty, code, a problem). */
export function cellOf(c: L10nCatalog, code: string, key: string): { text: string; mark?: 'none' | 'error' | 'code' | 'warning' | 'placeholders'; title?: string } {
  const language = c.languages.find((l) => l.code === code);
  if (!language) return { text: '—', mark: 'none', title: `${shortName(c)} has no ${code}` };
  const entry = language.entries[key];
  const problem = c.problems[key]?.[code];
  const where = `${basename(language.file)}:${entry?.line ?? language.line}`;
  const title = [problem && (problem.detail ? `${problem.label}: ${problem.detail}` : problem.label), entry?.value, where].filter(Boolean).join('\n');
  if (!entry) return { text: problem?.problem === 'missing' ? 'missing' : '', mark: 'error', title };
  if (problem?.problem === 'empty') return { text: 'empty', mark: 'error', title };
  if (entry.kind === 'code') return { text: 'ƒ ' + entry.value.replace(/\s+/g, ' '), mark: 'code', title };
  const text = entry.value.replace(/\n/g, '⏎');
  if (problem?.problem === 'placeholders') return { text, mark: 'placeholders', title };
  if (problem) return { text, mark: 'warning', title };
  return { text, title };
}

export function basename(path: string): string {
  return path.split(/[\\/]/).pop() ?? path;
}

/** "Texts on Screen" in the status line. */
export function onScreenStatus(keys: number, matches: { language: string }[], notFound: string[]): string {
  const counts = new Map<string, number>();
  for (const m of matches) counts.set(m.language, (counts.get(m.language) ?? 0) + 1);
  const languages = [...counts].sort((a, b) => b[1] - a[1]).map(([l, n]) => `${l} ${n}`).join(', ');
  return `${keys} key(s) on the screen` + (languages ? ` (matched in ${languages})` : '')
    + (notFound.length ? `; ${notFound.length} text(s) in no catalog (written in the code?): ${notFound.slice(0, 6).map((t) => `"${t.slice(0, 40)}"`).join(', ')}` : '.');
}
