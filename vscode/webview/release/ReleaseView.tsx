// The Ship → Release tab (docs/vscode/ship/store-checks.md; the plugin's ReleasePanel): Store Checks, Security and
// App Size. Store Checks lists what App Store Connect and Google Play check, grouped by area (worst first, the areas
// with something to fix open), with the chosen finding's detail below; a double-click or Enter opens its file at the
// line. The checks run the first time the tab is shown (they read only the project) and on Check Again.
import { useEffect, useRef, useState } from 'react';
import type { ReleaseChecks, ReleaseFinding } from '../../src/protocol/generated';
import { areasOf, type ReleaseRunState, PLATFORM_LABEL, SEVERITY_ICON, SEVERITY_LABEL, whereOf } from '../../src/release/checks';
import { command, on, onRaw, pageState, request, savePageState } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';

const TABS = ['Store Checks', 'Security', 'App Size'] as const;
type Tab = (typeof TABS)[number];

export function ReleaseView({ active }: { active: boolean }) {
  const [tab, setTab] = useState<Tab>(() => (TABS as readonly string[]).includes(pageState().releaseTab ?? '') ? pageState().releaseTab as Tab : 'Store Checks');
  const choose = (t: Tab) => {
    setTab(t);
    savePageState({ releaseTab: t });
  };
  return (
    <div className="release">
      <div className="tab-row" role="tablist" aria-label="Release">
        {TABS.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => choose(t)}>{t}</button>
        ))}
      </div>
      {tab === 'Store Checks'
        ? <StoreChecks active={active} />
        : <p className="muted release-empty">{tab} is not in the VS Code extension yet.</p>}
    </div>
  );
}

const INTRO = 'What App Store Connect and Google Play check: privacy manifest, permission texts, icons, launch screens, versions, permissions.';

function StoreChecks({ active }: { active: boolean }) {
  const [result, setResult] = useState<ReleaseChecks>();
  const [running, setRunning] = useState(false);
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
      on('release/storeChecks', show),
      onRaw('view/release', (p) => {
        const s = p as ReleaseRunState;
        if (s.kind !== 'store') return;
        setRunning(s.running);
        if (s.running) ran.current = true;
        if (!s.running && s.error) setError(s.error);
      }),
    ];
    return () => offs.forEach((off) => off());
  }, []);

  // The last result (a run from the palette or an agent), else a run the first time the tab is shown.
  useEffect(() => {
    if (!active || ran.current) return;
    ran.current = true;
    void request('release.getStoreChecks', {}).then((r) => {
      if (r.summary) show(r);
      else command('dockside.runStoreChecks');
    }, () => command('dockside.runStoreChecks'));
  }, [active]);

  const toggleShowPassed = () => {
    setShowPassed(!showPassed);
    savePageState({ releaseShowPassed: !showPassed });
  };
  const open = (f: ReleaseFinding) => f.file && command('dockside.openFinding', f.file, f.line ?? 0);

  const areas = result ? areasOf(result.findings ?? [], showPassed) : [];
  const line = running ? 'Checking…' : error ?? result?.summary ?? INTRO;
  return (
    <div className="release-checks">
      <div className="logs-toolbar" role="toolbar" aria-label="Store Checks">
        <ToolbarButton icon="refresh" title="Check Again: read the project again" disabled={running} onClick={() => command('dockside.runStoreChecks')} />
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
