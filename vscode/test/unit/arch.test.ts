import { describe, expect, it } from 'vitest';
import { shouldScan, supportTag, useRange } from '../../src/arch/arch';

describe('old-architecture hints', () => {
  it("scan the app's code that uses React Native, not node_modules or declarations", () => {
    expect(shouldScan('typescriptreact', '/app/src/Map.tsx', "import { View } from 'react-native';")).toBe(true);
    expect(shouldScan('javascript', '/app/src/a.js', 'require("react-native")')).toBe(true);
    // The plugin's inspection test: a file without react-native is not marked.
    expect(shouldScan('typescript', '/app/src/util.ts', 'export const x = (a: any) => a.setNativeProps({});')).toBe(false);
    expect(shouldScan('typescript', '/app/node_modules/x/index.ts', "'react-native'")).toBe(false);
    expect(shouldScan('typescript', '/app/types/rn.d.ts', "'react-native'")).toBe(false);
    expect(shouldScan('json', '/app/package.json', '"react-native"')).toBe(false);
  });

  it('underline the API name, past the dot of .setNativeProps', () => {
    const at = (line: string, column: number, api: string) => { const r = useRange(line, column, api); return line.slice(r.start, r.end); };
    expect(at('  NativeModules.MapManager.zoom(2);', 2, 'NativeModules.MapManager')).toBe('NativeModules.MapManager');
    expect(at('  return findNodeHandle(ref.current);', 9, 'findNodeHandle')).toBe('findNodeHandle');
    expect(at('  r.current.setNativeProps({});', 11, 'setNativeProps')).toBe('setNativeProps');
    // Columns are UTF-16 offsets, as VS Code's: an emoji before the match counts two.
    const emoji = "const s = '🙂'; findNodeHandle(r);";
    expect(at(emoji, emoji.indexOf('findNodeHandle'), 'findNodeHandle')).toBe('findNodeHandle');
    expect(useRange('abc', 10, 'findNodeHandle')).toEqual({ start: 3, end: 3 });
  });

  it('tags the libraries that run only through the interop layer', () => {
    expect(supportTag(false)).toBe('interop only');
    expect(supportTag(true)).toBe('');
  });
});
