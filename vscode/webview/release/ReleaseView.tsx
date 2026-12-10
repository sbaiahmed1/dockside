// The Ship → Release tab (docs/vscode/ship/store-checks.md, security-checks.md; the plugin's ReleasePanel): Store
// Checks, Security and App Size. Each checks tab lists its findings grouped by area (worst first, the areas with
// something to fix open), with the chosen finding's detail below; a double-click or Enter opens its file at the line.
// The checks run the first time their tab is shown and on Check Again; a run from the palette shows its tab.
import { useEffect, useRef, useState } from 'react';
import type { ReleaseChecks, ReleaseFinding } from '../../src/protocol/generated';
import { areasOf, CHECKS, type ChecksKind, PLATFORM_LABEL, type ReleaseRunState, SEVERITY_ICON, SEVERITY_LABEL, whereOf } from '../../src/release/checks';
import { command, onRaw, pageState, request, requestRaw, savePageState } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';

const TABS = ['Store Checks', 'Security', 'App Size'] as const;
type Tab = (typeof TABS)[number];
const KIND_OF: Partial<Record<Tab, ChecksKind>> = { 'Store Checks': 'store', Security: 'security' };

export function ReleaseView({ active }: { active: boolean }) {
  const [tab, setTab] = useState<Tab>(() => (TABS as readonly string[]).includes(pageState().releaseTab ?? '') ? pageState().releaseTab as Tab : 'Store Checks');
  const choose = (t: Tab) => {
    setTab(t);
    savePageState({ releaseTab: t });
  };
  useEffect(() => onRaw('view/release', (p) => {
    const s = p as ReleaseRunState;
    if (s.running) choose(CHECKS[s.kind].tab);
  }), []);
  const kind = KIND_OF[tab];
  return (
    <div className="release">
      <div className="tab-row" role="tablist" aria-label="Release">
        {TABS.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => choose(t)}>{t}</button>
        ))}
      </div>
      {kind
        ? <ChecksView key={kind} kind={kind} active={active} />
        : <p className="muted release-empty">{tab} is not in the VS Code extension yet.</p>}
    </div>
  );
}

function ChecksView({ kind, active }: { kind: ChecksKind; active: boolean }) {
  const spec = CHECKS[kind];
  const [result, setResult] = useState<ReleaseChecks>();
  const [running, setRunning] = useState(false);
  const [status, setStatus] = useState<string | null>();
  const [error, setError] = useState<string>();
  const [showPassed, setShowPassed] = useState(pageState().releaseShowPassed ?? true);
  const [closed, setClosed] = useState<Record<string, boolean>>({});
  const [selected, setSelected] = useState<ReleaseFinding>();
  const ran = useRef(false);

  const show = (r: ReleaseChecks) => {
    setResult(r);
    setError(undefined);
    setClosed({});
    setSelected(undefined);
  };

  useEffect(() => {
    const offs = [
      onRaw(spec.event, (r) => show(r as ReleaseChecks)),
      onRaw('release/status', (s) => setStatus((s as { text?: string | null }).text ?? null)),
      onRaw('view/release', (p) => {
        const s = p as ReleaseRunState;
        if (s.kind !== kind) return;
        setRunning(s.running);
        if (s.running) ran.current = true;
        if (!s.running && s.error) setError(s.error);
      }),
    ];
    void request('release.getStatus', {}).then((s) => setStatus(s.text ?? null), () => undefined);
    return () => offs.forEach((off) => off());
  }, [kind]);

  // The last result (a run from the palette or an agent), else a run the first time the tab is shown.
  useEffect(() => {
    if (!active || ran.current) return;
    ran.current = true;
    void (requestRaw(spec.last, {}) as Promise<ReleaseChecks>).then((r) => {
      if (r.summary) show(r);
      else command(spec.command);
    }, () => command(spec.command));
  }, [active]);

  const toggleShowPassed = () => {
    setShowPassed(!showPassed);
    savePageState({ releaseShowPassed: !showPassed });
  };
  const open = (f: ReleaseFinding) => f.file && command('dockside.openFinding', f.file, f.line ?? 0);

  const areas = result ? areasOf(result.findings ?? [], showPassed) : [];
  const line = running ? status ?? 'Checking…' : error ?? result?.summary ?? spec.intro;
  return (
    <div className="release-checks">
      <div className="logs-toolbar" role="toolbar" aria-label={spec.tab}>
        <ToolbarButton icon="refresh" title={kind === 'store' ? 'Check Again: read the project again' : 'Check Again: read the project (and the running app) again'}
          disabled={running} onClick={() => command(spec.command)} />
        <ToolbarButton icon="pass" title="Show Passed Checks" checked={showPassed} onClick={toggleShowPassed} />
      </div>
      <div className="release-summary" role="status">
        <div className="release-summary-line">{running && <Icon name="loading" spin />} {line}</div>
        {!running && !error && result?.notes?.map((n) => <div key={n}>{n}</div>)}
      </div>
      <div className="release-split">
        <div className="release-tree" role="tree" aria-label="Findings">
          {areas.map((a) => {
            const isOpen = closed[a.name] === undefined ? a.open : !closed[a.name];
            return (
              <div key={a.name} role="treeitem" aria-expanded={isOpen}>
                <div className="release-row release-area" onClick={() => setClosed((c) => ({ ...c, [a.name]: isOpen }))}>
                  <Icon name={isOpen ? 'chevron-down' : 'chevron-right'} />
                  <span className={`release-severity ${a.worst}`}><Icon name={SEVERITY_ICON[a.worst]} /></span>
                  <b>{a.name}</b>
                  <span className="muted-inline">{a.count}</span>
                </div>
                {isOpen && a.findings.map((f, i) => {
                  const where = whereOf(f);
                  return (
                    <div key={`${f.title}-${i}`} role="treeitem" tabIndex={0} aria-selected={selected === f}
                      className={`release-row release-finding${selected === f ? ' selected' : ''}`}
                      onClick={() => setSelected(f)} onDoubleClick={() => open(f)}
                      onKeyDown={(e) => { if (e.key === 'Enter') open(f); }}>
                      <span className={`release-severity ${f.severity}`} title={SEVERITY_LABEL[f.severity]}><Icon name={SEVERITY_ICON[f.severity]} /></span>
                      <span className="release-title">{f.title}</span>
                      <span className="muted-inline">{PLATFORM_LABEL[f.platform]}</span>
                      {where && <span className="release-where">{where}</span>}
                    </div>
                  );
                })}
              </div>
            );
          })}
          {result && !areas.length && !error && <p className="muted">{(result.findings ?? []).length ? 'Every check passed.' : 'Nothing to check.'}</p>}
        </div>
        <div className="release-detail">
          {selected
            ? <>
                <p><b>{selected.title}</b> <span className="muted-inline">· {SEVERITY_LABEL[selected.severity]} · {PLATFORM_LABEL[selected.platform]}</span></p>
                {selected.detail && <p className="release-detail-text">{selected.detail}</p>}
                {selected.file && <p className="muted-inline">{selected.file}{(selected.line ?? 0) > 0 ? `:${selected.line}` : ''} (double-click to open)</p>}
              </>
            : <p className="muted">Select a finding to see what to do.</p>}
        </div>
      </div>
    </div>
  );
}
