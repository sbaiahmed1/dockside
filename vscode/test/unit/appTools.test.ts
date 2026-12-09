import { describe, expect, it } from 'vitest';
import type { AppArgInfo } from '../../src/protocol/generated';
import { argError, entriesOf, entryKey, formError, initialText, resultValue } from '../../src/apptools/args';

// "Fill the cart" of examples/expo-app/src/shop/dev-tools.ts, as appTools.list gives it.
const items: AppArgInfo = { name: 'items', type: 'number', default: '3', description: 'How many lines' };
const price: AppArgInfo = { name: 'price', type: 'number', default: '4.5' };
const gift: AppArgInfo = { name: 'gift', type: 'boolean' };
const size: AppArgInfo = { name: 'size', type: 'string', choices: ['S', 'M', 'L'] };

describe('the App tab form', () => {
  it('starts each field from its default, a choice list from its first choice', () => {
    expect([items, price].map(initialText)).toEqual(['3', '4.5']);
    expect(initialText(gift)).toBe('false');
    expect(initialText({ ...gift, default: 'true' })).toBe('true');
    expect(initialText(size)).toBe('S');
    expect(initialText({ name: 'note', type: 'string' })).toBe('');
  });

  it('refuses what does not fit the type, and leaves an empty number to its default', () => {
    expect(argError(items, 'abc')).toBe('items must be a number.');
    expect(argError(items, ' 2 ')).toBeUndefined();
    expect(argError(items, '')).toBeUndefined();
    expect(argError(gift, 'yes')).toBe('gift must be a boolean.');
    expect(argError(gift, 'TRUE')).toBeUndefined();
    expect(formError([items, price], { items: '2', price: 'x' })).toBe('price must be a number.');
    expect(formError([items, price], { items: '2', price: '1.25' })).toBeUndefined();
  });

  it('lists commands, then panels, with keys that tell them apart', () => {
    const list = entriesOf([{ name: 'Cart' }], [{ name: 'Cart' }, { name: 'Orders' }]);
    expect(list.map((e) => e.kind)).toEqual(['command', 'panel', 'panel']);
    expect(new Set(list.map(entryKey)).size).toBe(3);
    expect(entriesOf()).toEqual([]);
  });

  it('shows what came back, and "Nothing returned" for nothing', () => {
    expect(resultValue('{"lines":3,"total":13.5}')).toEqual({ lines: 3, total: 13.5 });
    expect(resultValue('0')).toBe(0);
    expect(resultValue('null')).toBeUndefined();
    expect(resultValue(undefined)).toBeUndefined();
  });
});
