// The Network tab's helpers, apart from the view so they can be tested: the list kept from batches of changes, the
// search, the cells' text and the waterfall (as the plugin's NetworkPanel).
import type { NetworkRule, RequestSummary } from '../../src/protocol/generated';

/** As the daemon keeps them (NetworkService.MAX_REQUESTS). */
export const MAX_REQUESTS = 1000;

/** Applies a batch of changed requests: an id seen before is replaced in place, a new one goes at the end. */
export function merge(list: RequestSummary[], changed: RequestSummary[]): RequestSummary[] {
  if (!changed.length) return list;
  const next = list.slice();
  const index = new Map(next.map((r, i) => [r.id, i]));
  for (const r of changed) {
    const at = index.get(r.id);
    if (at === undefined) {
      index.set(r.id, next.length);
      next.push(r);
    } else {
      next[at] = r;
    }
  }
  return next.length > MAX_REQUESTS ? next.slice(next.length - MAX_REQUESTS) : next;
}

/** By URL text, method, or GraphQL operation as listed or labelled (case ignored). */
export function matches(r: RequestSummary, search: string): boolean {
  const text = search.trim().toLowerCase();
  return !text || r.url.toLowerCase().includes(text) || r.method.toLowerCase() === text ||
    r.name.toLowerCase().includes(text) || (r.graphql ?? []).some((op) => op.label.toLowerCase().includes(text));
}

export function statusText(r: RequestSummary): string {
  return r.error ? 'failed' : r.status != null ? String(r.status) : r.isWebSocket ? 'WS' : 'pending';
}

export type StatusClass = 'ok' | 'redirect' | 'failed' | 'pending' | 'other';

export function statusClass(r: RequestSummary): StatusClass {
  const s = r.status ?? 0;
  if (r.error || s >= 400 || r.graphqlErrors != null) return 'failed';
  if (s >= 300) return 'redirect';
  if (s >= 200) return 'ok';
  return !r.finished && r.status == null ? 'pending' : 'other';
}

export function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} kB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

export function formatMillis(ms: number): string {
  return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(2)} s`;
}

/** Host and folder of the URL, shown greyed after the name. */
export function where(url: string): string {
  try {
    const u = new URL(url);
    return u.host + u.pathname.slice(0, Math.max(0, u.pathname.lastIndexOf('/')));
  } catch {
    return '';
  }
}

/** The time range the waterfall column covers: from the first start to the last end. */
export function timeRange(list: RequestSummary[]): [number, number] {
  if (!list.length) return [0, 0.001];
  let start = Infinity;
  let end = -Infinity;
  for (const r of list) {
    start = Math.min(start, r.startTime);
    end = Math.max(end, r.endTime ?? r.responseTime ?? r.startTime);
  }
  return [start, Math.max(end, start + 0.001)];
}

/** Waiting (start to first byte) and download (first byte to end) as fractions of [range]. */
export function bars(r: RequestSummary, [start, end]: [number, number]): { wait: [number, number]; download?: [number, number] } {
  const x = (t: number) => Math.min(1, Math.max(0, (t - start) / (end - start)));
  const waitEnd = r.responseTime ?? r.endTime ?? end;
  return {
    wait: [x(r.startTime), x(waitEnd)],
    download: r.endTime != null ? [x(waitEnd), x(r.endTime)] : undefined,
  };
}

/** Time to first byte and download time, in ms, for the Timing tab. */
export function timing(r: RequestSummary): { waiting?: number; download?: number } {
  return {
    waiting: r.responseTime != null ? Math.round((r.responseTime - r.startTime) * 1000) : undefined,
    download: r.responseTime != null && r.endTime != null ? Math.round((r.endTime - r.responseTime) * 1000) : undefined,
  };
}

/** Query string parameters, decoded. */
export function queryParameters(url: string): [string, string][] {
  const q = url.includes('?') ? url.slice(url.indexOf('?') + 1).split('#')[0] : '';
  return q.split('&').filter(Boolean).map((p) => {
    const at = p.indexOf('=');
    return [decode(at < 0 ? p : p.slice(0, at)), decode(at < 0 ? '' : p.slice(at + 1))];
  });
}

function decode(s: string): string {
  try {
    return decodeURIComponent(s.replace(/\+/g, ' '));
  } catch {
    return s;
  }
}

/** A body as JSON when it parses, else form fields for a form body, else undefined (shown raw). */
export function structured(body: string, contentType = ''): unknown {
  const text = body.trim();
  if (text.startsWith('{') || text.startsWith('[')) {
    try {
      return JSON.parse(text);
    } catch {
      return undefined;
    }
  }
  if (contentType.includes('application/x-www-form-urlencoded')) return Object.fromEntries(queryParameters(`?${text}`));
  return undefined;
}

export function headerValue(headers: string[][], name: string): string {
  return headers.find((h) => h[0].toLowerCase() === name.toLowerCase())?.[1] ?? '';
}

/** "Name: value" lines, as the Resend form edits them, back to pairs (lines without a name are left out). */
export function parseHeaders(text: string): string[][] {
  return text.split('\n').flatMap((line) => {
    const at = line.indexOf(':');
    if (at <= 0) return [];
    const name = line.slice(0, at).trim();
    return name ? [[name, line.slice(at + 1).trim()]] : [];
  });
}

/** A new rule row, as the plugin's dialog adds it. */
export function newRule(): NetworkRule {
  return { url: '/api/', action: 'mock', status: 200, body: '{}', contentType: 'application/json', delayMs: 0 };
}
