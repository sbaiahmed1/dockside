import { describe, expect, it } from 'vitest';
import type { NetworkLab, RequestSummary } from '../../src/protocol/generated';
import { labSummary } from '../../src/network/rules';
import { bars, newRule, formatMillis, formatSize, matches, merge, MAX_REQUESTS, parseHeaders, queryParameters, statusClass, statusText, structured, timeRange, timing, where } from '../../webview/network/format';

const req = (id: string, over: Partial<RequestSummary> = {}): RequestSummary => ({
  id, url: `https://api.example.com/shop/${id}?q=1`, name: id, method: 'GET', statusText: '', type: 'Fetch', mimeType: 'application/json',
  size: 0, startTime: 10, isWebSocket: false, finished: false, wallTimeMillis: 0, ...over,
});

describe('merge', () => {
  it('replaces a request seen before in place and adds new ones at the end', () => {
    const list = merge([], [req('a'), req('b')]);
    const next = merge(list, [req('a', { status: 200 }), req('c')]);
    expect(next.map((r) => r.id)).toEqual(['a', 'b', 'c']);
    expect(next[0].status).toBe(200);
  });

  it('keeps the newest requests past the limit', () => {
    const many = Array.from({ length: MAX_REQUESTS + 5 }, (_, i) => req(String(i)));
    const list = merge([], many);
    expect(list).toHaveLength(MAX_REQUESTS);
    expect(list[0].id).toBe('5');
  });
});

describe('cells', () => {
  it('searches by URL text or by method', () => {
    expect(matches(req('a'), 'SHOP/A')).toBe(true);
    expect(matches(req('a', { method: 'POST' }), 'post')).toBe(true);
    expect(matches(req('a'), 'pos')).toBe(false);
    expect(matches(req('a'), '  ')).toBe(true);
    const graphql = req('a', { graphql: [{ label: 'query GetUser', name: 'GetUser' }] });
    expect(matches(graphql, 'getuser')).toBe(true);
    expect(matches(graphql, 'GetPosts')).toBe(false);
    // An operation without a name is found by what its row says.
    expect(matches(req('a', { name: '(anonymous query)', graphql: [{ label: 'query (anonymous)' }] }), 'anonymous q')).toBe(true);
  });

  it('shows the status and its class', () => {
    expect(statusText(req('a'))).toBe('pending');
    expect(statusClass(req('a'))).toBe('pending');
    expect(statusText(req('a', { status: 404, finished: true }))).toBe('404');
    expect(statusClass(req('a', { status: 404, finished: true }))).toBe('failed');
    expect(statusClass(req('a', { status: 304, finished: true }))).toBe('redirect');
    expect(statusClass(req('a', { status: 200, finished: true, graphqlErrors: 'Not authorised' }))).toBe('failed');
    expect(statusText(req('a', { status: 200, finished: true, graphqlErrors: 'Not authorised' }))).toBe('200');
    // An error whose message is empty is still an error.
    expect(statusClass(req('a', { status: 200, finished: true, graphqlErrors: '' }))).toBe('failed');
    expect(statusText(req('a', { error: 'Network request failed', finished: true }))).toBe('failed');
    expect(statusText(req('a', { isWebSocket: true }))).toBe('WS');
  });

  it('formats sizes, times and the URL folder', () => {
    expect(formatSize(512)).toBe('512 B');
    expect(formatSize(2048)).toBe('2.0 kB');
    expect(formatSize(3 * 1024 * 1024)).toBe('3.0 MB');
    expect(formatMillis(250)).toBe('250 ms');
    expect(formatMillis(1500)).toBe('1.50 s');
    expect(where('https://api.example.com/shop/items/1')).toBe('api.example.com/shop/items');
    expect(where('not a url')).toBe('');
  });
});

describe('waterfall and timing', () => {
  const done = req('a', { startTime: 10, responseTime: 10.2, endTime: 10.5, finished: true });
  it('spans the first start to the last end', () => {
    expect(timeRange([done, req('b', { startTime: 11 })])).toEqual([10, 11]);
    expect(timeRange([])).toEqual([0, 0.001]);
  });

  it('splits a request into waiting and download', () => {
    const b = bars(done, [10, 11]);
    expect(b.wait[0]).toBeCloseTo(0);
    expect(b.wait[1]).toBeCloseTo(0.2);
    expect(b.download![1]).toBeCloseTo(0.5);
    expect(bars(req('p', { startTime: 10.5 }), [10, 11]).download).toBeUndefined();
    expect(timing(done)).toEqual({ waiting: 200, download: 300 });
  });
});

describe('bodies and headers', () => {
  it('reads JSON and form bodies, and leaves other text raw', () => {
    expect(structured('{"a":1}')).toEqual({ a: 1 });
    expect(structured('a=1&b=x+y', 'application/x-www-form-urlencoded')).toEqual({ a: '1', b: 'x y' });
    expect(structured('hello')).toBeUndefined();
    expect(structured('{broken')).toBeUndefined();
  });

  it('decodes query parameters', () => {
    expect(queryParameters('https://x/y?a=1&b=%20c#top')).toEqual([['a', '1'], ['b', ' c']]);
    expect(queryParameters('https://x/y')).toEqual([]);
  });

  it('parses "Name: value" lines', () => {
    expect(parseHeaders('Accept: */*\nbad line\n: empty\nX-Time: 10:30')).toEqual([['Accept', '*/*'], ['X-Time', '10:30']]);
  });
});

describe('labSummary', () => {
  const lab = { profile: 'none', profileLabel: 'No throttling', loss: 0, rules: [], held: [] } as NetworkLab;
  it('says nothing while the traffic is left alone', () => {
    expect(labSummary(lab)).toBeUndefined();
  });
  it('names the profile, the loss and the rules', () => {
    expect(labSummary({ ...lab, profile: 'slow3g', profileLabel: 'Slow 3G', loss: 10, rules: [newRule(), newRule()] })).toBe('Slow 3G · 10% loss · 2 rules');
    expect(labSummary({ ...lab, rules: [newRule()] })).toBe('1 rule');
  });
});
