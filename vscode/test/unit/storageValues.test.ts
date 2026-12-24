import { describe, expect, it } from 'vitest';
import { JSON_TEXT } from '../../src/state/json';
import {
  cell, editable, emptyValueText, entryMeta, fileName, folderStatus, NOTHING_FOUND, parentOf, parseValuePath, queryStatus, rowFields, rowsOf, sourceKey, sources, sourceTitle,
  tableOf, tableSql, valuePath, valueTree,
} from '../../src/storage/values';

// A storage.list answer as the example app gives it (redux-persist keeps each slice as JSON text).
const persist = '{"cart":"{\\"items\\":[{\\"id\\":1,\\"qty\\":2}]}","_persist":"{\\"version\\":-1,\\"rehydrated\\":true}"}';
const stores = [
  { kind: 'asyncStorage', label: 'Async Storage', entries: [{ key: 'persist:root', value: persist }, { key: 'note', value: '' }] },
  { kind: 'mmkv', id: 'mmkv.default', label: 'MMKV · mmkv.default', entries: [{ key: 'launches', value: '3', type: 'number' }] },
  { kind: 'secureStore', label: 'SecureStore (keys the app used)', entries: [] },
];

describe('storage sources', () => {
  it('lists the stores with their counts, then the databases and the files', () => {
    const all = sources(stores, ['shop.db']);
    expect(all.map(sourceTitle)).toEqual(['Async Storage (2)', 'MMKV · mmkv.default (1)', 'SecureStore (keys the app used) (0)', 'SQLite · shop.db', 'Files']);
    expect(all.map(sourceKey)).toEqual(['asyncStorage:', 'mmkv:mmkv.default', 'secureStore:', 'db:shop.db', 'files:']);
    expect(NOTHING_FOUND).toBe('No Async Storage, MMKV, SecureStore or expo-sqlite in the app.');
  });

  it('names a file, its folder and what a folder holds', () => {
    expect([fileName('Documents/a b/x.txt'), fileName('tmp')]).toEqual(['x.txt', 'tmp']);
    expect([parentOf('Documents/a b/x.txt'), parentOf('tmp')]).toEqual(['Documents/a b', '']);
    expect(folderStatus('', [])).toBe("The app's data folder · 0 item(s)");
    expect(folderStatus('tmp', [{ path: 'tmp/x', folder: false, size: 1, modifiedMillis: 0 }])).toBe('tmp · 1 item(s)');
  });

  it('decodes a redux-persist value, slices marked as JSON strings', () => {
    const tree = valueTree(persist) as Record<string, unknown>;
    expect(tree.cart).toEqual({ [JSON_TEXT]: { items: [{ id: 1, qty: 2 }] } });
    expect(tree._persist).toEqual({ [JSON_TEXT]: { version: -1, rehydrated: true } });
    expect(valueTree('plain text')).toBeUndefined();
  });

  it('tells a value: its store, type and size, or that it is empty', () => {
    expect(entryMeta(stores[1], stores[1].entries[0])).toBe('MMKV · mmkv.default · number · 1 B');
    expect(emptyValueText(null)).toBe('No value (null)');
    expect(emptyValueText('')).toBe('Empty string');
    expect(emptyValueText('x')).toBeUndefined();
  });

  it('edits JSON indented, and plain text as it is', () => {
    expect(editable('[1,{"a":2}]')).toBe('[\n  1,\n  {\n    "a": 2\n  }\n]');
    expect(editable('hello')).toBe('hello');
    expect(editable('{broken')).toBe('{broken');
  });

  it('names an opened value, and reads the name back', () => {
    const path = valuePath('mmkv', 'mmkv.default', 'user/token', true);
    expect(path).toBe('/mmkv/mmkv.default/user%2Ftoken.json');
    expect(parseValuePath(path)).toEqual({ kind: 'mmkv', id: 'mmkv.default', key: 'user/token' });
    expect(parseValuePath(valuePath('asyncStorage', undefined, 'a b', false))).toEqual({ kind: 'asyncStorage', id: undefined, key: 'a b' });
  });
});

describe('storage cells and SQL', () => {
  it('reads cells on one line: JSON summed up, NULL greyed, numbers right', () => {
    expect(cell(null, false, 1)).toEqual({ text: 'NULL', cls: 'muted' });
    expect(cell(null, true, 1)).toEqual({ text: 'null', cls: 'muted' });
    expect(cell('42.5', false, 0)).toEqual({ text: '42.5', cls: 'number' });
    expect(cell('42', true, 1)).toEqual({ text: '42' });
    expect(cell('launches', true, 0)).toEqual({ text: 'launches', cls: 'key' });
    expect(cell('number', true, 2)).toEqual({ text: 'number', cls: 'type' });
    expect(cell('', true, 1)).toEqual({ text: 'empty', cls: 'muted' });
    expect(cell('a\nb', false, 1)).toEqual({ text: 'a b' });
    expect(cell('{"a":1}', false, 1).text).toContain('a');
  });

  it('tells what SQL did', () => {
    expect(queryStatus({ columns: ['id'], rows: [['1'], ['2']] })).toBe('2 row(s)');
    expect(queryStatus({ changes: 1 })).toBe('1 row(s) changed');
    expect(queryStatus({ error: 'SQL error: no such table: nope' })).toBe('SQL error: no such table: nope');
    expect(queryStatus({})).toBe('0 row(s)');
  });

  it('opens a table, names it in a row, and unfolds JSON cells', () => {
    expect(tableSql('order "items"')).toBe('SELECT * FROM "order ""items""" LIMIT 100');
    expect(tableOf('SELECT * FROM "orders" LIMIT 100')).toBe('orders');
    expect(tableOf('select id from items where 1')).toBe('items');
    const r = rowsOf({ columns: ['id', 'lines', 'note'], rows: [['1', '[{"sku":"A"}]', null]] as unknown as string[][] });
    expect(rowFields(r.columns, r.rows[0])).toEqual({ id: '1', lines: [{ sku: 'A' }], note: null });
  });
});
