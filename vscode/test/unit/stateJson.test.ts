// The plugin's JsonTreeTest and StatePanel renderers, replayed on the State tab's tree.
import { describe, expect, it } from 'vitest';
import { changeParts, isQuiet, labelParts, oneLine, shownEntries, storeTitle } from '../../src/state/entries';
import { allOpen, decodeNested, initialOpen, JSON_TEXT, pathText, pretty, reveal, rowText, visibleRows } from '../../src/state/json';

const texts = (root: unknown, open: ReadonlySet<string>, plain = false) => visibleRows(root, open).map((r) => rowText(r, plain));

describe('the State tree', () => {
  it('sums up folded values as Redux DevTools does, special values as their text', () => {
    const v = { counter: { value: 3 }, list: [1, 2, 3], fn: { __dockside: 'ƒ add()' }, name: 'Ada' };
    expect(texts(v, initialOpen(v))).toEqual(['counter: { value: 3 }', 'list: [ 1, 2, 3 ]  3 items', 'fn: ƒ add()', 'name: "Ada"']);
  });

  it('keeps the folds across states, and starts again when told', () => {
    const first = { clients: { list: [{ name: 'Ada' }], selected: null }, ui: { theme: 'light' } };
    let open: Set<string> = initialOpen(first);
    const r = reveal(first, ['clients', 'list', 0], open);
    open = r.open;
    expect(r.path).toEqual(['clients', 'list', 0]);
    const second = { clients: { list: [{ name: 'Ada' }, { name: 'Grace' }], selected: 1 }, ui: { theme: 'light' } };
    expect(texts(second, open)).toEqual([
      'clients: {2 keys}', 'list: [2 items]', '0: { name: "Ada" }', '1: { name: "Grace" }', 'selected: 1', 'ui: { theme: "light" }',
    ]);
    const third = { clients: { list: [] }, ui: { theme: 'dark' } };
    expect(texts(third, initialOpen(third))).toEqual(['clients: { list: [] }', 'ui: { theme: "dark" }']);
  });

  it('unfolds a lone value down to where there is more than one, and headers one level as plain text', () => {
    const one = { queries: [{ key: ['profile'], state: { status: 'success', data: { a: 1 } } }] };
    expect(texts(one, initialOpen(one))).toEqual([
      'queries: [1 item]', '0: {2 keys}', 'key: [ "profile" ]  1 item', 'state: { status: "success", data: {…} }',
    ]);
    const headers = { General: { 'Request URL': 'https://api.example.com/clients' }, 'Response Headers (1)': { 'content-type': 'application/json' } };
    expect(texts(headers, initialOpen(headers, 1), true)).toEqual([
      'General: {1 key}', 'Request URL: https://api.example.com/clients', 'Response Headers (1): {1 key}', 'content-type: application/json',
    ]);
  });

  it('shows Maps, Sets and cut lists, and stops a reveal where the path ends', () => {
    const v = { m: { '__dockside:Map': [['a', 1]] }, s: { '__dockside:Set': [1, 2] }, big: [1, { __dockside: '… 98 more' }] };
    const open = allOpen(v);
    expect(texts(v, open)).toEqual(['m: Map(1)', '0: [2 items]', '0: "a"', '1: 1', 's: Set(2)', '0: 1', '1: 2', 'big: [2 items]', '0: 1', '… 98 more']);
    expect(reveal(v, ['big', 5], new Set()).path).toEqual(['big']);
  });

  it('decodes JSON kept in strings (redux-persist), marks it, and copies what it held', () => {
    const v = decodeNested({ root: '{"auth":"{\\"token\\":\\"x\\"}","n":1}', plain: '{not json' }) as Record<string, unknown>;
    expect(v.plain).toBe('{not json');
    const rows = visibleRows(v, allOpen(v));
    expect(rows.map((r) => rowText(r))).toEqual(['root: {2 keys}', 'auth: {1 key}', 'token: "x"', 'n: 1', 'plain: "{not json"']);
    expect(Object.keys(v.root as object)).toEqual([JSON_TEXT]);
    expect(pretty(v.root)).toBe(JSON.stringify({ auth: { [JSON_TEXT]: { token: 'x' } }, n: 1 }, null, 2));
    expect(pretty({ __dockside: 'undefined' })).toBe('undefined');
    expect(pathText(['clients', 'list', 1, 'name'])).toBe('clients.list[1].name');
  });
});

describe('the action log', () => {
  const entry = (seq: number, label: string, changeCount = 1, thunk = false) => ({ seq, time: 0, label, thunk, changes: [], changeCount });

  it('greys thunks and entries that changed nothing, and lightens the type prefix', () => {
    expect(isQuiet(entry(1, '(found)', 0))).toBe(false);
    expect(isQuiet(entry(2, 'noop', 0))).toBe(true);
    expect(isQuiet(entry(3, 'load', 0, true))).toBe(true);
    expect(labelParts(entry(4, 'clients/list/select'))).toEqual({ prefix: 'clients/list/', name: 'select' });
    expect(labelParts(entry(5, 'clients/load', 0, true))).toEqual({ prefix: 'ƒ ', name: 'clients/load' });
    expect(storeTitle({ name: 'store', kind: 'react-query' })).toBe('store  ·  React Query');
  });

  it('lists newest first, filtered by label', () => {
    const h = [entry(1, '(found)'), entry(2, 'counter/increment'), entry(3, 'todos/add'), entry(4, 'counter/decrement')];
    expect(shownEntries(h, '').map((e) => e.seq)).toEqual([4, 3, 2, 1]);
    expect(shownEntries(h, 'COUNTER').map((e) => e.seq)).toEqual([4, 2]);
  });

  it('writes a change on one line', () => {
    expect(changeParts({ kind: 'changed', before: 1, after: 2 })).toEqual({ before: '1', after: '2' });
    expect(changeParts({ kind: 'added', after: { id: 1 } })).toEqual({ word: 'added', after: '{ id: 1 }' });
    expect(changeParts({ kind: 'removed', before: 'x'.repeat(130) }).before).toBe(`"${'x'.repeat(120)}…"`);
    expect(oneLine({ __dockside: 'ƒ go()' })).toBe('ƒ go()');
    expect(oneLine(null)).toBe('null');
  });
});
