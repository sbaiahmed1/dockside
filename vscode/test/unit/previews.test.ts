import { describe, expect, it } from 'vitest';
import type { PreviewProp } from '../../src/protocol/generated';
import { comparisonText, fileLine, propNote, valueOf } from '../../webview/preview/previews';

const prop = (p: Partial<PreviewProp>): PreviewProp => ({ name: 'x', type: 'string', editable: true, value: null, set: true, choices: [], ...p });

describe('previews tab', () => {
  it('names the call by file and line', () => {
    expect(fileLine({ file: '/app/src/app/dev-lab.tsx', line: 338, column: 1 })).toBe('dev-lab.tsx:338');
  });

  it('notes a default or a prop left out', () => {
    expect(propNote(prop({}))).toBe('');
    expect(propNote(prop({ set: false }))).toBe(', not set');
    expect(propNote(prop({ set: false, value: 'md' }))).toBe(', default "md"');
    expect(propNote(prop({ set: false, value: 2 }))).toBe(', default 2');
  });

  it('reads a text field as the prop type wants', () => {
    expect(valueOf(prop({ set: false }), '')).toBeNull();
    expect(valueOf(prop({}), '')).toBe('');
    expect(valueOf(prop({ type: 'number' }), '3.5')).toBe(3.5);
    expect(valueOf(prop({ type: 'number' }), 'abc')).toBe('abc');
    expect(valueOf(prop({ type: 'object' }), '{"a":1}')).toEqual({ a: 1 });
    expect(valueOf(prop({ type: 'object' }), '{a')).toBe('{a');
  });

  it('says how a preview compared', () => {
    const base = { preview: 'Card', changedShare: 0, changed: false, baselineMissing: false };
    expect(comparisonText(base)).toBe('unchanged');
    expect(comparisonText({ ...base, changed: true, changedShare: 0.0123 })).toBe('changed: 1.23% of pixels');
    expect(comparisonText({ ...base, changed: true, baselineMissing: true, changedShare: 1 })).toBe('no baseline picture');
    expect(comparisonText({ ...base, changed: true, problem: 'Could not open it' })).toBe('Could not open it');
  });
});
