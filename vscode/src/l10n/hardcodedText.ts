// "Not translated": text written in the JSX of a translated app (the plugin's HardcodedTextInspection). Only in files
// that import Text from react-native, of an app that uses an i18n library (the file imports one, or the nearest
// package.json lists one).
import * as fs from 'node:fs';
import * as path from 'node:path';
import * as ts from 'typescript';
import { parseJsx, reactNativeImports } from '../a11y/jsxA11y';

export const LIBRARIES = ['i18next', 'react-i18next', 'i18n-js', '@lingui/react', '@lingui/core', 'react-intl', 'typesafe-i18n', 'react-native-localize-i18n'];

export interface HardcodedText {
  start: number;
  end: number;
  message: string;
}

function escape(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&');
}

export function importsI18n(text: string): boolean {
  return LIBRARIES.some((lib) => new RegExp(`from\\s+['"]${escape(lib)}['"]`).test(text));
}

/** Whether the package.json closest to [file] depends on an i18n library. */
export function usesI18n(file: string): boolean {
  let dir = path.dirname(file);
  for (;;) {
    const pkg = path.join(dir, 'package.json');
    if (fs.existsSync(pkg)) {
      try {
        const text = fs.readFileSync(pkg, 'utf8');
        return LIBRARIES.some((lib) => text.includes(`"${lib}"`));
      } catch {
        return false;
      }
    }
    const up = path.dirname(dir);
    if (up === dir) return false;
    dir = up;
  }
}

export function message(text: string): string {
  return `Not translated: "${text.slice(0, 40)}" is shown in this language whatever the user's. Use the app's translations (t(…)).`;
}

/** The literal texts of react-native <Text> elements in [text]; [appUsesI18n] stands for the package.json check. */
export function hardcodedTexts(file: string, text: string, appUsesI18n: (file: string) => boolean = usesI18n): HardcodedText[] {
  const imports = reactNativeImports(text);
  const textTags = new Set([...imports].filter(([, name]) => name === 'Text').map(([local]) => local));
  if (!textTags.size) return [];
  if (!importsI18n(text) && !appUsesI18n(file)) return [];
  const source = parseJsx(file, text);
  const out: HardcodedText[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isJsxText(node) && ts.isJsxElement(node.parent) && textTags.has(node.parent.openingElement.tagName.getText(source))) {
      const raw = node.getText(source);
      const trimmed = raw.trim();
      if ((trimmed.match(/\p{L}/gu)?.length ?? 0) >= 2) {
        const start = node.getStart(source) + raw.indexOf(trimmed);
        out.push({ start, end: start + trimmed.length, message: message(trimmed) });
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(source);
  return out;
}
