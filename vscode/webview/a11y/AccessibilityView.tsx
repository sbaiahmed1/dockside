// The Accessibility tab (docs/vscode/inspect/accessibility.md; the plugin's AccessibilityPanel): the last audit's
// issues, what the screen reader focuses and announces, and what iOS or Android expose. A click outlines it on the
// device; a double-click opens its code. The audits run through the extension's commands, which show their progress.
import { useEffect, useRef, useState } from 'react';
import type { A11yResult, A11yTask } from '../../src/protocol/generated';
import { command, on, pageState, request, savePageState } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';
import { nativeTitle, readerTitle, SEVERITIES, shownIssues, summary, where } from './summary';

type Tab = 'issues' | 'reader' | 'native';

export function AccessibilityView({ active }: { active: boolean }) {
  const [result, setResult] = useState<A11yResult>();
  const [outlined, setOutlined] = useState(false);
  const [task, setTask] = useState<A11yTask>({});
  const [note, setNote] = useState<string>();
  const [tab, setTab] = useState<Tab>('issues');
  const [selected, setSelected] = useState<number>();
  const [hidden, setHidden] = useState<string[]>(pageState().a11yHidden ?? []);
  const audited = useRef(false);

  useEffect(() => {
    const offs = [
      on('a11y/result', (s) => {
        setResult(s.result ?? undefined);
        setOutlined(s.outlined ?? false);
      }),
      on('a11y/task', (t) => setTask(t)),
    ];
    void request('a11y.get', {}).then((s) => {
      setResult(s.result ?? undefined);
      setOutlined(s.outlined ?? false);
    }, () => undefined);
    void request('a11y.getTask', {}).then(setTask, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);
  useEffect(() => setSelected(undefined), [result, tab]);

  // Audited when the tab is first shown, so it is never empty for no reason (when the app runs).
  useEffect(() => {
    if (!active || audited.current) return;
    audited.current = true;
    void Promise.all([request('a11y.get', {}), request('run.getState', {})]).then(([s, r]) => {
      if (!s.result && r.run.state === 'launched') command('dockside.a11y.audit');
    }, () => undefined);
  }, [active]);

  const toggle = (severity: string) => {
    const next = hidden.includes(severity) ? hidden.filter((s) => s !== severity) : [...hidden, severity];
    setHidden(next);
    savePageState({ a11yHidden: next });
  };
  const open = async (target: { issue?: number; stop?: number }, name: string) => {
    const r = await request('a11y.open', target).catch((e: Error) => ({ opened: false, message: e.message }));
    setNote(r.opened ? undefined : r.message ?? `No source location in this project for ${name}.`);
  };
  const show = (target: { issue?: number; stop?: number; native?: number }) => void request('a11y.show', target).catch(() => undefined);

  const issues = shownIssues(result, hidden);
  const running = !!task.task;
  const line = running ? `${task.task}: ${task.text ?? '…'}` : note ?? (result ? summary(result) : 'Run the audit to check the screen the app shows.');
  return (
    <div className="a11y">
      <div className="logs-toolbar" role="toolbar" aria-label="Accessibility">
        <ToolbarButton icon="refresh" title="Run Audit: check the screen the app shows" disabled={running} onClick={() => command('dockside.a11y.audit')} />
        <ToolbarButton icon="run-all" disabled={running}
          title="Run Full Audit: also watches for content moving on its own, and checks the screen at the largest text size, in dark mode, with Increase Contrast (iOS) and in landscape; your device settings are restored afterwards"
          onClick={() => command('dockside.a11y.fullAudit')} />
        <ToolbarButton icon="list-flat" disabled={running}
          title="Audit Every Screen: opens every route of the app (Expo Router files or React Navigation screens), audits each, then returns to this screen"
          onClick={() => command('dockside.a11y.auditAllScreens')} />
        {running && <ToolbarButton icon="debug-stop" title="Cancel the Audit" onClick={() => command('dockside.a11y.cancel')} />}
        <ToolbarButton icon="save-all" disabled={!result || running}
          title="Save as Baseline: later audits show what is new, fixed and still open (.dockside/accessibility-baseline.json)"
          onClick={() => command('dockside.a11y.saveBaseline')} />
        <ToolbarButton icon="export" disabled={!result}
          title="Export Report…: an EN 301 549 conformance report (HTML), or JSON / JUnit XML for CI" onClick={() => command('dockside.a11y.export')} />
        <ToolbarButton icon="inspect" title="Outline Issues on Device" checked={outlined}
          onClick={() => void request('a11y.setOutlined', { on: !outlined }).catch(() => undefined)} />
        <span className="toolbar-separator" />
        {SEVERITIES.map((s) => (
          <ToolbarButton key={s.severity} icon={s.icon} title={s.label} checked={!hidden.includes(s.severity)} onClick={() => toggle(s.severity)} />
        ))}
      </div>
      <div className="a11y-summary" role="status" title={line}>
        {running && <Icon name="loading" spin />} {line}
      </div>
      <div className="tab-row" role="tablist" aria-label="Accessibility results">
        {([['issues', 'Issues'], ['reader', readerTitle(result)], ['native', nativeTitle(result)]] as [Tab, string][]).map(([t, title]) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>{title}</button>
        ))}
      </div>
      <div className="a11y-table" role="tabpanel">
        {tab === 'issues' && (
          <>
            <div className="a11y-row a11y-issue a11y-head"><span /><span>Issue</span><span>Component</span><span>Reference</span><span>Details</span></div>
            {issues.map((i) => (
              <div key={i.index} className={`a11y-row a11y-issue${selected === i.index ? ' selected' : ''}`} title={`${i.standard}\n\n${i.message}`}
                onClick={() => { setSelected(i.index); show({ issue: i.index }); }}
                onDoubleClick={() => void open({ issue: i.index }, i.component)}>
                <span className={`a11y-severity ${i.severity}`} title={i.severity}><Icon name={i.severity === 'info' ? 'info' : i.severity} /></span>
                <span>{i.isNew && <span className="a11y-new">New</span>}{i.title}</span>
                <span>{where(i)}</span>
                <span>{i.reference}</span>
                <span>{i.message}</span>
              </div>
            ))}
            {!issues.length && <p className="muted">{result ? (result.issues.length ? 'No issue of the severities shown.' : 'No issues found.') : 'Run the audit to check the screen the app shows.'}</p>}
          </>
        )}
        {tab === 'reader' && (
          <>
            <div className="a11y-row a11y-stop a11y-head"><span>#</span><span>Announces</span><span>Component</span></div>
            {(result?.focus ?? []).map((s) => (
              <div key={s.index} className={`a11y-row a11y-stop${selected === s.index ? ' selected' : ''}`}
                onClick={() => { setSelected(s.index); show({ stop: s.index }); }}
                onDoubleClick={() => void open({ stop: s.index }, s.component)}>
                <span>{s.order}</span>
                <span>“{s.announcement || '(nothing)'}”</span>
                <span>{s.component}  ·  {s.element}</span>
              </div>
            ))}
            {!result?.focus.length && <p className="muted">Run the audit to see what the screen reader focuses and announces.</p>}
          </>
        )}
        {tab === 'native' && (
          <>
            <div className="a11y-row a11y-native a11y-head"><span>Role</span><span>Label and value</span><span>Status</span></div>
            {(result?.native ?? []).map((n, i) => (
              <div key={i} className={`a11y-row a11y-native${selected === i ? ' selected' : ''}${n.status === 'In the React model' ? '' : ' a11y-mismatch'}`}
                onClick={() => { setSelected(i); show({ native: i }); }}>
                <span>{n.role}</span>
                <span>{n.text}</span>
                <span>{n.status}</span>
              </div>
            ))}
            {!result?.native?.length && (
              <p className="muted">{result && !result.native ? 'The native tree could not be read on this device.' : 'Run the audit to see what iOS or Android expose to the screen reader.'}</p>
            )}
          </>
        )}
      </div>
    </div>
  );
}
