import { describe, expect, it } from 'vitest';
import { jsValue, overrideText, planStyleEdit, type StylePlan } from '../../src/style/styleWriter';

/** Applies the plan's edits for [path] to [text], from the end. */
function apply(text: string, plan: StylePlan | undefined, path = '/app/a.tsx'): string {
  if (!plan) throw new Error('no plan');
  return plan.edits.filter((e) => e.path === path).sort((a, b) => b.start - a.start)
    .reduce((t, e) => t.slice(0, e.start) + e.text + t.slice(e.end), text);
}

describe('jsValue', () => {
  it('keeps numbers, booleans, objects and quoted text; quotes the rest', () => {
    expect(jsValue(' 24 ')).toBe('24');
    expect(jsValue('-1.5')).toBe('-1.5');
    expect(jsValue('true')).toBe('true');
    expect(jsValue('{ a: 1 }')).toBe('{ a: 1 }');
    expect(jsValue('"x"')).toBe('"x"');
    expect(jsValue('red')).toBe("'red'");
    expect(jsValue("it's")).toBe("'it\\'s'");
    expect(overrideText('red')).toBe('red');
    expect(overrideText(12)).toBe('12');
    expect(overrideText([{ scale: 2 }])).toBe('[{"scale":2}]');
  });
});

describe('planStyleEdit', () => {
  // As the plugin's StyleCodeWriter: a removed property takes its comma, not the space after it.
  it('replaces, removes and adds properties of an inline style', () => {
    const text = 'const A = () => (\n  <View style={{ padding: 8, margin: 4, color: "red" }} />\n);\n';
    const plan = planStyleEdit('/app/a.tsx', text, 2, { padding: '24', margin: null, borderRadius: '12' });
    expect(plan?.what).toBe('inline style');
    expect(apply(text, plan)).toBe('const A = () => (\n  <View style={{ padding: 24,  color: "red", borderRadius: 12 }} />\n);\n');
  });

  it('fills an empty inline object', () => {
    const text = '<View style={{}} />;\n';
    expect(apply(text, planStyleEdit('/app/a.tsx', text, 1, { padding: '2' }))).toBe('<View style={{ padding: 2 }} />;\n');
  });

  it('edits the StyleSheet.create entry a style refers to', () => {
    const text = [
      'const C = () => <View style={styles.card}><Text>hi</Text></View>;',
      'const styles = StyleSheet.create({',
      '  card: { padding: 8 },',
      '});',
      '',
    ].join('\n');
    const plan = planStyleEdit('/app/a.tsx', text, 1, { padding: '16', gap: '4' });
    expect(plan?.what).toBe('StyleSheet entry styles.card');
    expect(apply(text, plan)).toContain('  card: { padding: 16, gap: 4 },');
  });

  it('follows a style sheet imported from another file', () => {
    const text = "import { sheet as s } from './theme';\nconst C = () => <View style={s.box} />;\n";
    const theme = 'export const sheet = StyleSheet.create({ box: { margin: 1 } });\n';
    const plan = planStyleEdit('/app/a.tsx', text, 2, { margin: '3' }, (_from, spec) => (spec === './theme' ? { path: '/app/theme.ts', text: theme } : undefined));
    expect(plan?.what).toBe('StyleSheet entry s.box');
    expect(apply(theme, plan, '/app/theme.ts')).toBe('export const sheet = StyleSheet.create({ box: { margin: 3 } });\n');
  });

  it('edits the last object of a style array, or appends one', () => {
    const last = '<View style={[styles.a, { padding: 1 }]} />;\n';
    expect(apply(last, planStyleEdit('/app/a.tsx', last, 1, { padding: '5' }))).toBe('<View style={[styles.a, { padding: 5 }]} />;\n');
    const none = '<View style={[styles.a]} />;\n';
    const plan = planStyleEdit('/app/a.tsx', none, 1, { padding: '5' });
    expect(plan?.what).toBe('style array');
    expect(apply(none, plan)).toBe('<View style={[styles.a, { padding: 5 }]} />;\n');
    const empty = '<View style={[]} />;\n';
    expect(apply(empty, planStyleEdit('/app/a.tsx', empty, 1, { padding: '5' }))).toBe('<View style={[{ padding: 5 }]} />;\n');
  });

  it('wraps any other expression, and inserts a style when there is none', () => {
    const other = '<View style={pick()} />;\n';
    expect(apply(other, planStyleEdit('/app/a.tsx', other, 1, { padding: '5' }))).toBe('<View style={[pick(), { padding: 5 }]} />;\n');
    const bare = 'const x = <Animated.View testID="a">\n  <Text />\n</Animated.View>;\n';
    const plan = planStyleEdit('/app/a.tsx', bare, 1, { padding: '5', margin: null });
    expect(plan?.what).toBe('new style');
    expect(apply(bare, plan)).toBe('const x = <Animated.View style={{ padding: 5 }} testID="a">\n  <Text />\n</Animated.View>;\n');
  });

  it('gives up when no element starts on the line, or there is nothing to add', () => {
    const text = 'const x = 1;\n<View />;\n';
    expect(planStyleEdit('/app/a.tsx', text, 1, { padding: '5' })).toBeUndefined();
    expect(planStyleEdit('/app/a.tsx', text, 9, { padding: '5' })).toBeUndefined();
    expect(planStyleEdit('/app/a.tsx', text, 2, { padding: null })).toBeUndefined();
  });
});
