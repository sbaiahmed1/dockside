// The Crashes tab: the app's native crashes on the selected device, newest first, and the crashing thread of the one
// selected, with links into the project (docs/vscode/run-debug/crashes.md; the plugin's CrashesPanel).
import { useEffect, useState } from 'react';
import type { CrashFrame, CrashSummary } from '../../src/protocol/generated';
import { command, on, request, requestRaw } from '../bus';
import { Icon } from '../Toolbar';
import { crashTime, frameKind, keepSelection } from './format';

export function CrashesView() {
  const [crashes, setCrashes] = useState<CrashSummary[]>([]);
  const [selected, setSelected] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string>();

  const show = (list: CrashSummary[]) => {
    setCrashes(list);
    setSelected((s) => keepSelection(list, s));
  };

  const refresh = () => {
    setBusy(true);
    setMessage(undefined);
    request('crash.list', { refresh: true }).then((r) => show(r.crashes), (e: Error) => setMessage(e.message)).finally(() => setBusy(false));
  };

  // Read the device when the tab is first shown, then follow the list (a crash found after the app stopped answering).
  useEffect(() => {
    const off = on('crash/changed', (r) => show(r.crashes));
    refresh();
    return off;
  }, []);

  const crash = crashes.find((c) => c.id === selected);

  const copyReport = async () => {
    if (!crash) return;
    try {
      const { raw } = await request('crash.report', { id: crash.id });
      await requestRaw('view.copy', { text: raw });
      setMessage('Report copied.');
    } catch (e) {
      setMessage((e as Error).message);
    }
  };

  return (
    <div className="crashes">
      <div className="logs-toolbar">
        <button className="toolbar-button" title="Refresh" aria-label="Refresh" disabled={busy} onClick={refresh}>
          <Icon name="refresh" />
        </button>
        <button className="toolbar-button" title="Copy Report" aria-label="Copy Report" disabled={!crash} onClick={() => void copyReport()}>
          <Icon name="copy" />
        </button>
        <span className="muted-inline">{busy ? 'Reading the device…' : message ?? ''}</span>
      </div>
      <div className="network-split">
        <div className="crash-list" role="listbox" aria-label="Crashes" tabIndex={0} onKeyDown={(e) => {
          const i = crashes.findIndex((c) => c.id === selected);
          const next = e.key === 'ArrowDown' ? i + 1 : e.key === 'ArrowUp' ? i - 1 : -2;
          if (next === -2 || !crashes[next]) return;
          e.preventDefault();
          setSelected(crashes[next].id);
        }}>
          {crashes.length === 0 && <p className="muted">{busy ? '' : 'No crash of the app on this device.'}</p>}
          {crashes.map((c) => (
            <div key={c.id} role="option" aria-selected={c.id === selected} className={c.id === selected ? 'crash-row selected' : 'crash-row'} onClick={() => setSelected(c.id)}>
              <Icon name="error" />
              <span className="crash-title">{c.title}</span>
              {c.reason && <span className="crash-reason">{c.reason}</span>}
              <span className="muted-inline crash-time">{crashTime(c.time)}</span>
            </div>
          ))}
        </div>
        <div className="crash-detail">
          {crash ? <Detail crash={crash} /> : <p className="muted">Select a crash.</p>}
        </div>
      </div>
    </div>
  );
}

function Detail({ crash }: { crash: CrashSummary }) {
  return (
    <>
      <div className="crash-header">
        <div className="crash-title">{crash.title}</div>
        {crash.reason && <div className="crash-header-reason">{crash.reason}</div>}
        <div className="muted-inline">{crashTime(crash.time)} · crashing thread (links open the project’s code)</div>
      </div>
      <div className="crash-frames">
        {crash.frames.length === 0 && <p className="muted">The report has no frames for the crashing thread.</p>}
        {crash.frames.map((f, i) => <FrameLine key={i} frame={f} />)}
      </div>
    </>
  );
}

function FrameLine({ frame }: { frame: CrashFrame }) {
  const kind = frameKind(frame);
  if (kind !== 'link') return <div className={`crash-frame ${kind}`}>{frame.text}</div>;
  return (
    <div className="crash-frame">
      <a href="#" title={`${frame.file}${frame.line ? `:${frame.line}` : ''}`} onClick={(e) => {
        e.preventDefault();
        command('dockside.openSource', frame.file, frame.line ?? 1, 0);
      }}>{frame.text}</a>
    </div>
  );
}
