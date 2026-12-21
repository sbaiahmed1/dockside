// The Network tab: the app's fetch, XMLHttpRequest and WebSocket traffic, the selected request's headers, payload,
// response and timing, and the network lab (throttling, packet loss, mocks and breakpoints) with Edit and Resend and
// Copy as cURL (docs/vscode/run-debug/network.md; the plugin's NetworkPanel, NetworkRulesDialog and ResendDialog).
import { memo, useEffect, useMemo, useRef, useState } from 'react';
import type { NetworkLab, NetworkProfile, NetworkRule, RequestDetails, RequestDraft, RequestSummary, ResponseBody, RuleAction } from '../../src/protocol/generated';
import { command, on, request, requestRaw } from '../bus';
import { JsonTree } from '../JsonTree';
import { Initiator } from './Initiator';
import { Icon, ToolbarButton } from '../Toolbar';
import { onRevealRequest, takeRevealedRequest } from '../reveal';
import {
  bars, formatMillis, formatSize, headerValue, matches, merge, newRule, parseHeaders, queryParameters, statusClass, statusText, structured,
  timeRange, timing, where,
} from './format';

const PROFILES: { value: NetworkProfile; label: string }[] = [
  { value: 'none', label: 'No throttling' }, { value: 'fast4g', label: 'Fast 4G' }, { value: '4g', label: '4G' }, { value: '3g', label: '3G' },
  { value: 'slow3g', label: 'Slow 3G' }, { value: 'edge', label: 'EDGE' }, { value: 'offline', label: 'Offline' },
];
const LOSSES = [0, 5, 10, 25, 50];
const TABS = ['Headers', 'Payload', 'Response', 'Timing', 'Initiator'] as const;
type Tab = (typeof TABS)[number];

const copy = (text: string) => void requestRaw('view.copy', { text });

export function NetworkView() {
  const [requests, setRequests] = useState<RequestSummary[]>([]);
  const [lab, setLab] = useState<NetworkLab | undefined>();
  const [search, setSearch] = useState('');
  const [selectedId, setSelectedId] = useState<string | undefined>();
  const [rulesOpen, setRulesOpen] = useState(false);
  const [draft, setDraft] = useState<RequestDraft | undefined>();
  const [message, setMessage] = useState<string | undefined>();

  useEffect(() => {
    let pending: RequestSummary[][] | undefined = [];
    const offs = [
      on('network/requests', (changed) => (pending ? pending.push(changed) : setRequests((all) => merge(all, changed)))),
      on('network/cleared', () => {
        pending = pending && [];
        setRequests([]);
        setSelectedId(undefined);
      }),
      on('network/lab', setLab),
    ];
    void request('network.list', {}).then((s) => {
      setRequests((pending ?? []).reduce(merge, s.requests));
      pending = undefined;
    }, () => (pending = undefined));
    void request('network.getLab', {}).then(setLab, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);

  // The Timeline's Show in Network: the request selected, with the filter cleared so it is listed.
  useEffect(() => onRevealRequest((id) => {
    setSearch('');
    setSelectedId(id);
    takeRevealedRequest(id);
  }), []);

  const shown = useMemo(() => requests.filter((r) => matches(r, search)), [requests, search]);
  const range = useMemo(() => timeRange(shown), [shown]);
  const selected = requests.find((r) => r.id === selectedId);
  const canReplay = !!selected && !selected.isWebSocket;

  const say = (text: string) => {
    setMessage(text);
    window.setTimeout(() => setMessage((m) => (m === text ? undefined : m)), 4000);
  };
  const copyCurl = async () => {
    if (!selected) return;
    const { draft: d } = await request('network.draft', { id: selected.id });
    copy((await request('network.curl', { draft: d })).command);
    say('Copied as cURL.');
  };
  const editAndResend = async () => {
    if (!selected) return;
    setDraft((await request('network.draft', { id: selected.id })).draft);
  };

  return (
    <div className="network">
      <div className="logs-toolbar network-toolbar">
        <ToolbarButton icon="clear-all" title="Clear" onClick={() => void request('network.clear', {})} />
        <ToolbarButton icon="debug-rerun" title="Edit and Resend…" disabled={!canReplay} onClick={() => void editAndResend()} />
        <ToolbarButton icon="copy" title="Copy as cURL" disabled={!canReplay} onClick={() => void copyCurl()} />
        <ToolbarButton icon="link" title="Copy URL" disabled={!selected} onClick={() => { copy(selected!.url); say('Copied the URL.'); }} />
        <input className="logs-filter" type="search" placeholder="Filter by URL, method or GraphQL operation" aria-label="Filter" value={search} onChange={(e) => setSearch(e.target.value)} />
        <select className="logs-level" aria-label="Network conditions" title="Network conditions for the app's fetch and XMLHttpRequest requests"
          value={lab?.profile ?? 'none'} onChange={(e) => void request('network.setProfile', { profile: e.target.value as NetworkProfile })}>
          {PROFILES.map((p) => <option key={p.value} value={p.value}>{p.label}</option>)}
        </select>
        <select className="logs-level" aria-label="Packet loss" title="Share of requests dropped (packet loss)"
          value={lab?.loss ?? 0} onChange={(e) => void request('network.setLoss', { percent: Number(e.target.value) })}>
          {LOSSES.map((l) => <option key={l} value={l}>{l}% loss</option>)}
        </select>
        <button className={rulesOpen ? 'toolbar-text checked' : 'toolbar-text'} aria-pressed={rulesOpen} onClick={() => setRulesOpen((o) => !o)}
          title="Answer, fail or hold requests whose URL contains a text">
          Mocks &amp; Breakpoints{lab?.rules.length ? ` (${lab.rules.length})` : ''}
        </button>
      </div>
      {!!lab?.held.length && (
        <div className="network-held" role="status">
          <Icon name="debug-pause" />
          <span className="network-held-text" title={lab.held[0].url}>
            Held at a breakpoint: {lab.held[0].method} {lab.held[0].url}{lab.held.length > 1 ? ` (+${lab.held.length - 1} more)` : ''}
          </span>
          <button onClick={() => void request('network.release', { id: lab.held[0].id, proceed: true }).catch(() => undefined)}>Continue</button>
          <button className="secondary" onClick={() => void request('network.release', { id: lab.held[0].id, proceed: false }).catch(() => undefined)}>Fail</button>
        </div>
      )}
      {message && <div className="network-message" role="status">{message}</div>}
      {rulesOpen && lab && <RulesEditor rules={lab.rules} onClose={() => setRulesOpen(false)} />}
      {draft && <ResendForm draft={draft} onClose={() => setDraft(undefined)} onSent={() => say('Sent from the app: it shows in the list.')} />}
      <div className="network-split">
        <RequestTable requests={shown} total={requests.length} range={range} selectedId={selectedId} onSelect={setSelectedId} />
        <div className="network-detail">
          {selected ? <Details request={selected} /> : <p className="muted">Select a request to see its headers, payload, response and timing.</p>}
        </div>
      </div>
    </div>
  );
}

function RequestTable({ requests, total, range, selectedId, onSelect }: {
  requests: RequestSummary[]; total: number; range: [number, number]; selectedId?: string; onSelect(id: string): void;
}) {
  const scroller = useRef<HTMLDivElement>(null);
  const atEnd = useRef(true);
  useEffect(() => {
    const el = scroller.current;
    if (el && atEnd.current) el.scrollTop = el.scrollHeight;
  }, [requests]);
  // A request selected from elsewhere (the Timeline) is scrolled to.
  useEffect(() => scroller.current?.querySelector('.network-row.selected')?.scrollIntoView({ block: 'nearest' }), [selectedId]);
  const move = (by: number) => {
    const at = requests.findIndex((r) => r.id === selectedId);
    const next = requests[Math.min(requests.length - 1, Math.max(0, at + by))];
    if (next) onSelect(next.id);
  };
  return (
    <div className="network-table" ref={scroller} tabIndex={0} role="grid" aria-label="Requests" aria-rowcount={requests.length}
      onScroll={(e) => {
        const el = e.currentTarget;
        atEnd.current = el.scrollHeight - el.scrollTop - el.clientHeight < 4;
      }}
      onKeyDown={(e) => {
        if (e.key === 'ArrowDown') move(1);
        else if (e.key === 'ArrowUp') move(-1);
        else return;
        e.preventDefault();
      }}>
      <div className="network-row network-head" role="row">
        <span role="columnheader">Status</span><span role="columnheader">Method</span><span role="columnheader">Name</span>
        <span role="columnheader">Type</span><span role="columnheader">Size</span><span role="columnheader">Time</span><span role="columnheader">Waterfall</span>
      </div>
      {requests.length === 0 && (
        <p className="muted">{total ? 'No request matches the filter.' : 'No requests yet. Network activity appears here while the app runs.'}</p>
      )}
      {requests.map((r) => <Row key={r.id} r={r} range={range} selected={r.id === selectedId} onSelect={onSelect} />)}
    </div>
  );
}

const Row = memo(function Row({ r, range, selected, onSelect }: { r: RequestSummary; range: [number, number]; selected: boolean; onSelect(id: string): void }) {
  const cls = statusClass(r);
  const b = bars(r, range);
  return (
    <div className={`network-row${selected ? ' selected' : ''}${cls === 'pending' ? ' pending' : ''}`} role="row" aria-selected={selected} onClick={() => onSelect(r.id)}>
      <span className={`status-${cls}`}>{cls === 'ok' || cls === 'redirect' || cls === 'failed' ? '● ' : ''}{statusText(r)}</span>
      <span className="network-method">{r.method}</span>
      <span className={cls === 'failed' ? 'network-name failed' : 'network-name'} title={r.url}>
        {r.name}<span className="muted-inline network-where">{where(r.url)}</span>
      </span>
      <span>{r.type || r.mimeType}</span>
      <span>{r.size > 0 ? formatSize(r.size) : ''}</span>
      <span>{r.durationMillis != null ? formatMillis(r.durationMillis) : ''}</span>
      <span className="waterfall">
        <i className="wait" style={{ left: `${b.wait[0] * 100}%`, width: `max(2px, ${(b.wait[1] - b.wait[0]) * 100}%)` }} />
        {b.download && <i className={r.error ? 'download failed' : 'download'} style={{ left: `${b.download[0] * 100}%`, width: `max(2px, ${(b.download[1] - b.download[0]) * 100}%)` }} />}
      </span>
    </div>
  );
});

function Details({ request: r }: { request: RequestSummary }) {
  const [tab, setTab] = useState<Tab>('Headers');
  const [details, setDetails] = useState<RequestDetails | undefined>();
  const [body, setBody] = useState<ResponseBody | 'loading' | 'failed' | undefined>();

  // Again when the request changes (response, end): its headers and messages grow.
  useEffect(() => {
    let live = true;
    void request('network.details', { id: r.id }).then((d) => live && setDetails(d), () => live && setDetails(undefined));
    return () => { live = false; };
  }, [r]);
  useEffect(() => {
    let live = true;
    setBody(r.finished && !r.isWebSocket ? 'loading' : undefined);
    if (r.finished && !r.isWebSocket) void request('network.body', { id: r.id }).then((b) => live && setBody(b), () => live && setBody('failed'));
    return () => { live = false; };
  }, [r.id, r.finished]);

  const contentType = details ? headerValue(details.requestHeaders, 'content-type') : '';
  return (
    <div className="network-details">
      <div className="tab-row" role="tablist" aria-label="Request details">
        {TABS.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>
            {t === 'Response' && r.isWebSocket ? 'Messages' : t}
          </button>
        ))}
      </div>
      <div className="network-tab" role="tabpanel">
        {!details ? <p className="muted">Loading…</p>
          : tab === 'Headers' ? <JsonTree value={headersOf(r, details)} unfoldDepth={1} plainStrings />
            : tab === 'Payload' ? <Payload text={details.requestBody} contentType={contentType} />
              : tab === 'Response' ? <Response r={r} details={details} body={body} />
                : tab === 'Timing' ? <Timing r={r} />
                  : <Initiator r={r} frames={details.initiator ?? []} open={(f) => command('dockside.openSource', f.file, f.line, f.column)} />}
      </div>
    </div>
  );
}

/** General, query parameters, response and request headers: sections that fold, as in Chrome. */
function headersOf(r: RequestSummary, d: RequestDetails): Record<string, Record<string, string>> {
  const general: Record<string, string> = { 'Request URL': r.url, 'Request Method': r.method };
  if (r.status != null) general['Status Code'] = `${r.status} ${r.statusText ?? ''}`.trim();
  if (r.error) general.Error = r.error;
  if (r.durationMillis != null) general.Duration = formatMillis(r.durationMillis);
  if (r.size > 0) general.Size = formatSize(r.size);
  const sorted = (h: string[][]) => Object.fromEntries([...h].sort((a, b) => a[0].toLowerCase().localeCompare(b[0].toLowerCase())).map(([k, v]) => [k, v]));
  const out: Record<string, Record<string, string>> = { General: general };
  const ops = r.graphql ?? [];
  if (ops.length) {
    const graphql: Record<string, string> = {};
    ops.forEach((op, i) => {
      const n = ops.length > 1 ? ` ${i + 1}` : '';
      graphql[`Operation${n}`] = op.label;
      if (op.variables) graphql[`Variables${n}`] = op.variables;
    });
    if (r.graphqlErrors != null) graphql.Errors = r.graphqlErrors;
    out.GraphQL = graphql;
  }
  const query = queryParameters(r.url);
  if (query.length) out['Query String Parameters'] = Object.fromEntries(query);
  if (d.responseHeaders.length) out[`Response Headers (${d.responseHeaders.length})`] = sorted(d.responseHeaders);
  if (d.requestHeaders.length) out[`Request Headers (${d.requestHeaders.length})`] = sorted(d.requestHeaders);
  return out;
}

function Payload({ text, contentType }: { text?: string; contentType: string }) {
  if (!text) return <p className="muted">This request has no body.</p>;
  return <Body text={text} contentType={contentType} caption={[contentType.split(';')[0], formatSize(new TextEncoder().encode(text).length)].filter(Boolean).join(' · ')} />;
}

function Response({ r, details, body }: { r: RequestSummary; details: RequestDetails; body: ResponseBody | 'loading' | 'failed' | undefined }) {
  if (r.isWebSocket) {
    if (!(details.messages ?? []).length) return <p className="muted">{details.bodyDropped ? 'Older messages were let go to save memory.' : 'No messages yet.'}</p>;
    return (
      <div className="ws-messages">
        {details.bodyDropped && <p className="muted">Older messages were let go to save memory.</p>}
        {(details.messages ?? []).map((m, i) => (
          <div key={i} className={m.sent ? 'ws-message sent' : 'ws-message'}><Icon name={m.sent ? 'arrow-up' : 'arrow-down'} /><span>{m.data}</span></div>
        ))}
      </div>
    );
  }
  if (r.error) return <p className="muted">The request failed: {r.error}</p>;
  if (!r.finished) return <p className="muted">Waiting for the response…</p>;
  if (body === 'loading' || body === undefined) return <p className="muted">Loading…</p>;
  if (body === 'failed') return <p className="muted">The body is not available.</p>;
  if (body.body == null) return <p className="muted">{body.dropped ? 'The body was let go to save memory (Dockside keeps the most recent ones).' : 'The body is not available.'}</p>;
  if (body.base64) {
    if (r.mimeType.startsWith('image/')) return <img className="network-image" alt={r.name} src={`data:${r.mimeType};base64,${body.body}`} />;
    return <p className="muted">Binary data, {formatSize(Math.round((body.body.length * 3) / 4))}.</p>;
  }
  if (!body.body.length) return <p className="muted">The response has no body.</p>;
  return <Body text={body.body} contentType={r.mimeType} caption={[r.mimeType, r.size > 0 ? formatSize(r.size) : ''].filter(Boolean).join(' · ')} />;
}

/** JSON as a tree (or raw, on request), anything else as text. Very large text is cut, with a way to copy all of it. */
function Body({ text, contentType, caption }: { text: string; contentType: string; caption: string }) {
  const [raw, setRaw] = useState(false);
  const parsed = useMemo(() => structured(text, contentType), [text, contentType]);
  const shown = text.length > MAX_SHOWN ? `${text.slice(0, MAX_SHOWN)}\n… (${text.length - MAX_SHOWN} more characters)` : text;
  return (
    <div className="network-body">
      <div className="network-body-bar">
        <span className="muted-inline">{caption}</span>
        {parsed !== undefined && <button className="link-button" onClick={() => setRaw((x) => !x)}>{raw ? 'Tree' : 'Raw'}</button>}
        <button className="link-button" onClick={() => copy(text)}>Copy</button>
      </div>
      {parsed !== undefined && !raw ? <JsonTree value={parsed} /> : <pre className="network-raw">{shown}</pre>}
    </div>
  );
}

const MAX_SHOWN = 200_000;

function Timing({ r }: { r: RequestSummary }) {
  const t = timing(r);
  const total = r.durationMillis;
  const rows: [string, number | undefined, string][] = [['Waiting for the server (TTFB)', t.waiting, 'wait'], ['Content download', t.download, 'download']];
  let offset = 0;
  return (
    <div className="network-timing">
      <p className="muted-inline">Started at {new Date(r.wallTimeMillis).toLocaleTimeString(undefined, { hour12: false })}.{String(r.wallTimeMillis % 1000).padStart(3, '0')}</p>
      {rows.map(([label, ms, cls]) => {
        const left = total ? (offset / total) * 100 : 0;
        const width = total && ms != null ? Math.max(0.5, (ms / total) * 100) : 0;
        if (ms != null) offset += ms;
        return (
          <div key={label} className="timing-row">
            <span>{label}</span>
            <span className="timing-track">{ms != null && total ? <i className={cls} style={{ left: `${left}%`, width: `${width}%` }} /> : null}</span>
            <span>{ms != null ? formatMillis(ms) : '–'}</span>
          </div>
        );
      })}
      <div className="timing-row total"><span>Total</span><span /><span>{total != null ? formatMillis(total) : r.error ? 'failed' : 'pending'}</span></div>
    </div>
  );
}

const ACTIONS: { value: RuleAction; label: string }[] = [{ value: 'mock', label: 'Mock' }, { value: 'fail', label: 'Fail' }, { value: 'pause', label: 'Breakpoint' }];

/** The rules, edited in place and applied with Apply (as the plugin's dialog with OK). */
function RulesEditor({ rules, onClose }: { rules: NetworkRule[]; onClose(): void }) {
  const [rows, setRows] = useState<NetworkRule[]>(rules);
  const set = (i: number, change: Partial<NetworkRule>) => setRows((rs) => rs.map((r, j) => (i === j ? { ...r, ...change } : r)));
  const apply = async () => {
    await request('network.setRules', { rules: rows.filter((r) => r.url.trim()).map((r) => ({ ...r, method: r.method?.trim() || undefined })) });
    onClose();
  };
  return (
    <div className="network-form" role="region" aria-label="Mocks and breakpoints">
      <p className="muted-inline">Requests whose URL contains the text (and use the method, when set) are answered, failed or held. The first rule that matches wins.</p>
      <div className="rules-grid">
        <span>URL contains</span><span>Method</span><span>Action</span><span>Status</span><span>Body</span><span>Content type</span><span>Delay ms</span><span />
        {rows.map((r, i) => (
          <RuleRow key={i} rule={r} onChange={(c) => set(i, c)} onRemove={() => setRows((rs) => rs.filter((_, j) => j !== i))} />
        ))}
      </div>
      <div className="form-buttons">
        <button className="secondary" onClick={() => setRows((rs) => [...rs, newRule()])}><Icon name="add" /> Add Rule</button>
        <span className="spacer" />
        <button className="secondary" onClick={onClose}>Cancel</button>
        <button onClick={() => void apply()}>Apply</button>
      </div>
    </div>
  );
}

function RuleRow({ rule: r, onChange, onRemove }: { rule: NetworkRule; onChange(c: Partial<NetworkRule>): void; onRemove(): void }) {
  const mock = r.action === 'mock';
  return (
    <>
      <input aria-label="URL contains" value={r.url} onChange={(e) => onChange({ url: e.target.value })} />
      <input aria-label="Method" placeholder="any" value={r.method ?? ''} onChange={(e) => onChange({ method: e.target.value.toUpperCase() })} />
      <select aria-label="Action" value={r.action} onChange={(e) => onChange({ action: e.target.value as RuleAction })}>
        {ACTIONS.map((a) => <option key={a.value} value={a.value}>{a.label}</option>)}
      </select>
      <input aria-label="Status" type="number" disabled={!mock} value={r.status} onChange={(e) => onChange({ status: Number(e.target.value) })} />
      <input aria-label="Body" disabled={!mock} value={r.body} onChange={(e) => onChange({ body: e.target.value })} />
      <input aria-label="Content type" disabled={!mock} value={r.contentType} onChange={(e) => onChange({ contentType: e.target.value })} />
      <input aria-label="Delay ms" type="number" min={0} disabled={r.action === 'pause'} value={r.delayMs} onChange={(e) => onChange({ delayMs: Number(e.target.value) })} />
      <ToolbarButton icon="trash" title="Remove Rule" onClick={onRemove} />
    </>
  );
}

/** Edit and Resend: sent from the app with its own fetch, so the new request shows in the list. */
function ResendForm({ draft, onClose, onSent }: { draft: RequestDraft; onClose(): void; onSent(): void }) {
  const [method, setMethod] = useState(draft.method);
  const [url, setUrl] = useState(draft.url);
  const [headers, setHeaders] = useState(draft.headers.map(([k, v]) => `${k}: ${v}`).join('\n'));
  const [body, setBody] = useState(draft.body ?? '');
  const [error, setError] = useState<string | undefined>();
  const current = (): RequestDraft => ({ method: method.trim().toUpperCase() || 'GET', url: url.trim(), headers: parseHeaders(headers), body: body || undefined });
  const send = async () => {
    const result = await request('network.resend', { draft: current() }).catch((e: Error) => ({ error: e.message }));
    if (result.error) return setError(result.error);
    onSent();
    onClose();
  };
  const copyCurl = async () => copy((await request('network.curl', { draft: current() })).command);
  return (
    <div className="network-form resend" role="region" aria-label="Edit and Resend">
      <div className="resend-line">
        <input aria-label="Method" className="resend-method" value={method} onChange={(e) => setMethod(e.target.value)} />
        <input aria-label="URL" className="resend-url" value={url} onChange={(e) => setUrl(e.target.value)} />
      </div>
      <label>Headers, one "Name: value" per line<textarea rows={4} value={headers} onChange={(e) => setHeaders(e.target.value)} /></label>
      <label>Body<textarea rows={4} value={body} onChange={(e) => setBody(e.target.value)} /></label>
      {error && <p className="error-text" role="alert">{error}</p>}
      <div className="form-buttons">
        <button className="secondary" onClick={() => void copyCurl()}>Copy as cURL</button>
        <span className="spacer" />
        <button className="secondary" onClick={onClose}>Cancel</button>
        <button onClick={() => void send()}>Send</button>
      </div>
    </div>
  );
}
