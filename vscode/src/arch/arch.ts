// Ship → New Arch (docs/vscode/ship/new-architecture.md): which files get the "Old architecture" hint, and the text
// a hint underlines. Pure, for tests.

const SOURCES = new Set(['javascript', 'javascriptreact', 'typescript', 'typescriptreact']);

/** The app's own JavaScript and TypeScript that uses React Native (as the plugin's inspection: not node_modules). */
export function shouldScan(languageId: string, path: string, text: string): boolean {
  return SOURCES.has(languageId) && !/[\\/]node_modules[\\/]/.test(path) && !path.endsWith('.d.ts') && text.includes('react-native');
}

/**
 * The characters of a line a use underlines: the API's name from [column] (a match like `.setNativeProps(` starts at
 * its dot, which is skipped). Clamped to the line.
 */
export function useRange(lineText: string, column: number, api: string): { start: number; end: number } {
  const start = Math.min(lineText.length, column + (lineText[column] === '.' ? 1 : 0));
  return { start, end: Math.min(lineText.length, start + api.length) };
}

/** "Interop only" for the libraries that run only through the interop layer. */
export function supportTag(ok: boolean): string {
  return ok ? '' : 'interop only';
}
