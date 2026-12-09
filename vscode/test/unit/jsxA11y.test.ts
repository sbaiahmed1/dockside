// The cases of the plugin's AccessibilityJsxInspectionTest, with the same expectations.
import { describe, expect, it } from 'vitest';
import { apply, check, combine, fixesFor, iconLabel, parseJsx, tagAt } from '../../src/a11y/jsxA11y';

const code = `import { Image, Pressable, Text, TextInput, View } from 'react-native';
import { Icon } from './icon';

export function Screen() {
  return (
    <View>
      <Pressable onPress={() => {}}>
        <Image source={require('./assets/share-alt.png')} />
      </Pressable>
      <Pressable accessibilityRole="button" onPress={() => {}}><Text>Save</Text></Pressable>
      <Pressable accessibilityRole="button" focusable={false} onPress={() => {}}><Text>Skip</Text></Pressable>
      <Text allowFontScaling={false}>Small print</Text>
      <TextInput placeholder="Email" keyboardType="email-address" />
      <View onResponderRelease={() => {}} onStartShouldSetResponder={() => true} />
      <View accessible accessibilityRole="adjustable" accessibilityLabel="Volume" />
      <Icon onPress={() => {}} />
    </View>
  );
}
`;

/** Applies the fix titled [title] of the file's problems, as choosing it in the light bulb. */
function applyFix(text: string, title: string): string {
  const all = check('Screen.tsx', text).flatMap((p) => fixesFor(p.rule, p.tag, p.message));
  const fix = all.find((f) => f.title === title);
  if (!fix) throw new Error(`no fix '${title}' in ${all.map((f) => f.title).join(', ')}`);
  return apply(text, fix.edits);
}

describe('accessibility checks as you type', () => {
  it('reports what the code shows', () => {
    const found = check('Screen.tsx', code).map((p) => p.message);
    const expected = [
      'Pressable element without accessibilityRole', 'Pressable element without text or accessibilityLabel',
      'focusable={false}', 'allowFontScaling={false}', 'named by its placeholder', 'autoComplete="email"',
      'Responds to touch but is not an accessible element', 'Adjustable element without increment and decrement',
    ];
    for (const e of expected) expect(found.some((m) => m.includes(e)), `${e} in ${found.join(' | ')}`).toBe(true);
    // One problem each, none for the labelled button or the app's own Icon.
    expect(found).toHaveLength(expected.length);
  });

  it('underlines the tag name', () => {
    const p = check('Screen.tsx', code)[0];
    expect(code.slice(p.start, p.end)).toBe('Pressable');
  });

  it('fixes edit the JSX', () => {
    let text = code;
    for (const title of ['Add accessibilityRole="button"', 'Add accessibilityLabel="Share"', 'Remove focusable', 'Remove allowFontScaling',
      'Add autoComplete="email"', 'Add accessibilityLabel="Email"']) text = applyFix(text, title);
    expect(text).toContain('<Pressable accessibilityLabel="Share" accessibilityRole="button" onPress');
    expect(text).toContain('<Pressable accessibilityRole="button" onPress={() => {}}><Text>Skip');
    expect(text).toContain('<Text>Small print</Text>');
    expect(text).toContain('<TextInput accessibilityLabel="Email" autoComplete="email" placeholder="Email"');
    expect(check('Screen.tsx', text).map((p) => p.rule).sort()).toEqual(['adjustable-no-actions', 'touch-only']);
  });

  it('ignores files without react-native', () => {
    expect(check('Web.tsx', "export const A = () => <button onClick={() => {}}><img src='x.png' /></button>;")).toEqual([]);
  });

  it('reports acting on touch down, and renames to onPress', () => {
    const send = `import { Pressable, Text, View } from 'react-native';
export function Send() {
  return (
    <View>
      <Pressable accessibilityRole="button" onPressIn={() => send()}><Text>Send</Text></Pressable>
      <Pressable accessibilityRole="button" onPressIn={() => highlight()} onPress={() => send()}><Text>Save</Text></Pressable>
    </View>
  );
}`;
    const found = check('Send.tsx', send);
    expect(found.map((p) => p.rule)).toEqual(['pointer-down']);
    const fixed = applyFix(send, 'Act on release: rename onPressIn to onPress');
    expect(fixed).toContain('<Pressable accessibilityRole="button" onPress={() => send()}><Text>Send');
  });

  it('names icons by what they do', () => {
    const cases: Record<string, string | undefined> = {
      'trash-outline': 'Delete', 'chevron.left': 'Back', 'ios-share': 'Share', 'heart-o': 'Favourite', 'eye-off': 'Hide',
      eye: 'Show', 'ellipsis-horizontal': 'More options', 'icons/close_circle.png': 'Close', 'align-left': undefined, logo: undefined,
    };
    for (const [name, label] of Object.entries(cases)) expect(iconLabel(name), name).toBe(label);
  });

  it('fixes every label of a file at once, each with its own', () => {
    const toolbar = `import { Pressable, View } from 'react-native';
import { Ionicons } from '@expo/vector-icons';
export function Toolbar() {
  return (
    <View>
      <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="trash-outline" /></Pressable>
      <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="share-social" /></Pressable>
      <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="settings-sharp" /></Pressable>
    </View>
  );
}`;
    const fixes = check('Toolbar.tsx', toolbar).map((p) => fixesFor(p.rule, p.tag, p.message)[0]);
    expect(new Set(fixes.map((f) => f.family))).toEqual(new Set(['Add accessibilityLabel']));
    const text = apply(toolbar, fixes.flatMap((f) => f.edits));
    for (const label of ['Delete', 'Share', 'Settings']) expect(text).toContain(`<Pressable accessibilityLabel="${label}" accessibilityRole`);
  });

  it('finds the element an audit issue points at, and fixes it', () => {
    const lab = `import { Pressable, Text } from 'react-native';
export const Link = () => (
  <Text
    style={{ color: 'blue' }}>Docs</Text>
);`;
    const file = parseJsx('Link.tsx', lab);
    const tag = tagAt(file, 3)!;
    expect(tag.tagName.getText()).toBe('Text');
    const [fix] = fixesFor('link-colour-only', tag);
    expect(apply(lab, fix.edits)).toContain("style={{ textDecorationLine: 'underline', color: 'blue' }}");
    expect(fixesFor('heading-not-marked', tag)[0].title).toBe('Add accessibilityRole="header"');
  });

  it('joins inserts at one place and drops overlapping edits', () => {
    expect(combine([{ start: 5, end: 5, text: ' a' }, { start: 5, end: 5, text: ' b' }, { start: 1, end: 3, text: '' }, { start: 2, end: 4, text: 'x' }]))
      .toEqual([{ start: 1, end: 3, text: '' }, { start: 5, end: 5, text: ' a b' }]);
  });
});
