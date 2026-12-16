import { describe, expect, it } from 'vitest';
import { jsxTagAt } from '../../src/inspector/jsx';
import { hierarchyRows, Latest, pickNote, placeRect } from '../../webview/device/inspect';

const screen = `import { Text, View } from 'react-native';

export default function Home() {
  return (
    <View style={styles.box}>
      <Text>Hello</Text>
      <>
        <Animated.View />
      </>
    </View>
  );
}
`;

describe('jsxTagAt', () => {
  const at = (needle: string, path = '/app/src/app/index.tsx', text = screen) => jsxTagAt(path, text, text.indexOf(needle));

  it('finds the innermost tag, from its name, its attributes or its children', () => {
    expect(at('Hello')).toEqual({ tagName: 'Text', line: 5, column: 6 });
    expect(at('Text>Hello')).toEqual({ tagName: 'Text', line: 5, column: 6 });
    expect(at('styles.box')).toEqual({ tagName: 'View', line: 4, column: 4 });
  });

  it('finds self-closing tags with a dotted name, and skips fragments', () => {
    expect(at('Animated')).toEqual({ tagName: 'Animated.View', line: 7, column: 8 });
    expect(at('<>')).toEqual({ tagName: 'View', line: 4, column: 4 });
  });

  it('finds nothing outside JSX, and reads JSX in .js files', () => {
    expect(at('export default')).toBeUndefined();
    const js = 'const A = () => <Pressable onPress={go} />;\n';
    expect(jsxTagAt('/app/a.js', js, js.indexOf('onPress'))).toEqual({ tagName: 'Pressable', line: 0, column: 16 });
  });

  it('parses the new text after an edit', () => {
    const edited = screen.replace('<Text>Hello</Text>', '<Text>Hi</Text>\n      <Image />');
    expect(at('Image', '/app/src/app/index.tsx', edited)?.tagName).toBe('Image');
  });
});

describe('the device view', () => {
  const result = {
    highlight: { x: 0.1, y: 0.2, width: 0.5, height: 0.1 },
    components: [
      { id: 3, name: 'RCTText', host: true },
      { id: 4, name: 'Text', host: false, location: { file: '/app/src/app/index.tsx', line: 12, column: 6 } },
      { id: 5, name: 'Home', host: false },
    ],
    primary: 1,
  };

  it('lists the hierarchy without host views that have no location, and marks the one a click opens', () => {
    const rows = hierarchyRows(result);
    expect(rows.map((r) => [r.item.name, r.where, r.primary])).toEqual([['Text', 'index.tsx:12', true], ['Home', undefined, false]]);
  });

  it('says why a pick opened nothing', () => {
    expect(pickNote({ components: [] }, false)).toMatch(/No React component/);
    expect(pickNote(result, false)).toBe('No source location for RCTText.');
    expect(pickNote(result, true)).toBeUndefined();
  });

  it('says when the pick is native UI, and what opened it', () => {
    const alertButton = { name: 'Native Button "OK"', host: true };
    const opener = { name: 'Alert.alert("Delete?")', host: false, location: { file: '/app/Downloads.tsx', line: 40, column: 4 } };
    const opened = { native: true, components: [alertButton, opener], primary: 1 };
    expect(pickNote(opened, true)).toBe('Native Button "OK" is native UI, opened by Alert.alert("Delete?").');
    expect(pickNote(opened, false)).toBe('Native Button "OK" is native UI, opened by Alert.alert("Delete?"), whose source could not be opened.');
    expect(pickNote({ native: true, components: [alertButton] }, false)).toMatch(/^Native Button "OK" is native UI: no React component draws it/);
    // The native element stays in the hierarchy, though it has no source.
    expect(hierarchyRows(opened).map((r) => r.item.name)).toEqual(['Native Button "OK"', 'Alert.alert("Delete?")']);
  });

  it('places an outline on the displayed screen', () => {
    expect(placeRect(result.highlight, { left: 10, top: 0, width: 200, height: 400 })).toEqual({ left: 30, top: 80, width: 100, height: 40 });
  });

  it('keeps one hover call in flight and sends only the latest move after it', async () => {
    const sent: number[] = [];
    let finish: () => void = () => undefined;
    const latest = new Latest<number>((v) => {
      sent.push(v);
      return new Promise<void>((r) => (finish = r));
    });
    latest.push(1);
    latest.push(2);
    latest.push(3);
    expect(sent).toEqual([1]);
    finish();
    await new Promise((r) => setTimeout(r, 0));
    expect(sent).toEqual([1, 3]);
  });
});
