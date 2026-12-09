import { describe, expect, it } from 'vitest';
import type { Component } from '../../src/protocol/generated';
import { ancestorsOf, filterTree, initialText, parentIds, parseInput, rootIds, singleChain, visibleRows } from '../../webview/components/tree';

const n = (id: number, name: string, children: Component[] = [], key?: string): Component => ({ id, name, host: false, key, children });
// App > Provider > Layout > { Tabs > [HomeTab > Home, ExploreTab], Toast }
const recorded: Component[] = [
  n(1, 'App', [n(2, 'Provider', [n(3, 'Layout', [
    n(4, 'Tabs', [n(5, 'HomeTab', [n(6, 'Home')], 'home'), n(7, 'ExploreTab', [], 'explore')]),
    n(8, 'Toast'),
  ])])]),
];

describe('components tree', () => {
  it('opens a first tree down the wrappers to the first branch', () => {
    expect([...singleChain(recorded)]).toEqual([1, 2, 3]);
    expect(visibleRows(recorded, singleChain(recorded), false).map((r) => r.node.name)).toEqual(['App', 'Provider', 'Layout', 'Tabs', 'Toast']);
  });

  it('keeps what is open across a new tree with the same ids', () => {
    const open = new Set([1, 2, 3, 4]);
    const next = structuredClone(recorded);
    next[0].children![0].children![0].children![0].children!.push(n(9, 'ShopTab'));
    expect(visibleRows(next, open, false).map((r) => r.node.name)).toEqual(['App', 'Provider', 'Layout', 'Tabs', 'HomeTab', 'ExploreTab', 'ShopTab', 'Toast']);
  });

  it('searches names and keys, keeping ancestors, everything open', () => {
    const found = filterTree(recorded, 'TAB');
    expect(visibleRows(found, new Set(), true).map((r) => r.node.name)).toEqual(['App', 'Provider', 'Layout', 'Tabs', 'HomeTab', 'ExploreTab']);
    expect(visibleRows(filterTree(recorded, 'explore'), new Set(), true).map((r) => r.node.name).at(-1)).toBe('ExploreTab');
    expect(filterTree(recorded, 'nothing')).toEqual([]);
  });

  it('expands all, collapses to the roots, and finds the way to a node', () => {
    expect([...parentIds(recorded)].sort()).toEqual([1, 2, 3, 4, 5]);
    expect(visibleRows(recorded, rootIds(recorded), false).map((r) => r.node.name)).toEqual(['App', 'Provider']);
    expect(ancestorsOf(recorded, 6)).toEqual([1, 2, 3, 4, 5]);
    expect(ancestorsOf(recorded, 42)).toBeUndefined();
  });

  it('reads what is typed as JSON, or as text over a string', () => {
    expect(parseInput('3', 'number')).toEqual({ value: 3 });
    expect(parseInput('{"a":1}', 'object')).toEqual({ value: { a: 1 } });
    expect(parseInput('hello', 'string')).toEqual({ value: 'hello' });
    expect(parseInput('"quoted"', 'string')).toEqual({ value: 'quoted' });
    expect(parseInput('42', 'string')).toEqual({ value: 42 });
    expect(parseInput('hello', 'number')).toBeUndefined();
    expect(initialText({ name: 'title', kind: 'string', preview: '"Hi"' })).toBe('Hi');
    expect(initialText({ name: 'n', kind: 'number', preview: '3' })).toBe('3');
  });
});
