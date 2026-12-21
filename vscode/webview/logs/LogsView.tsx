// The Logs tab: the app's JavaScript console and uncaught errors, each with a link to the project line that logged or
// threw it (docs/vscode/run-debug/logs.md; the plugin's LogsPanel).
import { memo, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { Frame, LogLevel, LogLine } from '../../src/protocol/generated';
import { command, on, pageState, request, savePageState } from '../bus';
import { Icon } from '../Toolbar';
import { LEVELS, visible } from './filter';

/** As the daemon keeps them (LogService.MAX_ENTRIES). */
const MAX_ENTRIES = 5000;
/** Project frames listed under an error. */
const MAX_FRAMES = 8;

export function LogsView() {
  const saved = pageState().logs;
  const [entries, setEntries] = useState<LogLine[]>([]);
  const [min, setMin] = useState<LogLevel>(saved?.min ?? 'debug');
  const [timestamps, setTimestamps] = useState(saved?.timestamps ?? false);
  const [text, setText] = useState('');
  const scroller = useRef<HTMLDivElement>(null);
  const atEnd = useRef(true);

  useEffect(() => {
    let pending: LogLine[] | undefined = [];
    const add = (more: LogLine[]) => setEntries((all) => {
      const next = all.concat(more);
      return next.length > MAX_ENTRIES ? next.slice(next.length - MAX_ENTRIES) : next;
    });
    const offs = [
      on('log/entries', (lines) => (pending ? pending.push(...lines) : add(lines))),
      on('log/cleared', () => {
        pending = pending && [];
        setEntries([]);
      }),
    ];
    void request('log.get', {}).then((s) => {
      setEntries(s.entries.concat(pending ?? []).slice(-MAX_ENTRIES));
      pending = undefined;
    }, () => (pending = undefined));
    return () => offs.forEach((off) => off());
  }, []);

  useEffect(() => savePageState({ logs: { min, timestamps } }), [min, timestamps]);

  const shown = useMemo(() => visible(entries, { min, text }), [entries, min, text]);

  useLayoutEffect(() => {
    const el = scroller.current;
    if (el && atEnd.current) el.scrollTop = el.scrollHeight;
  }, [shown, timestamps]);

  return (
    <div className="logs">
      <div className="logs-toolbar">
        <button className="toolbar-button" title="Clear Logs" aria-label="Clear Logs" onClick={() => void request('log.clear', {})}>
          <Icon name="clear-all" />
        </button>
        <select className="logs-level" aria-label="Level" value={min} onChange={(e) => setMin(e.target.value as LogLevel)}>
          {LEVELS.map((l) => <option key={l.min} value={l.min}>{l.label}</option>)}
        </select>
        <button
          className={timestamps ? 'toolbar-button checked' : 'toolbar-button'}
          title="Show Timestamps"
          aria-label="Show Timestamps"
          aria-pressed={timestamps}
          onClick={() => setTimestamps((t) => !t)}
        >
          <Icon name="watch" />
        </button>
        <input className="logs-filter" type="search" placeholder="Filter" aria-label="Filter" value={text} onChange={(e) => setText(e.target.value)} />
        <span className="muted-inline">{shown.length === entries.length ? `${entries.length}` : `${shown.length} of ${entries.length}`}</span>
      </div>
      <div
        className="logs-list"
        ref={scroller}
        tabIndex={0}
        onScroll={(e) => {
          const el = e.currentTarget;
          atEnd.current = el.scrollHeight - el.scrollTop - el.clientHeight < 4;
        }}
      >
        {shown.length === 0 && (
          <p className="muted">{entries.length ? 'No log matches the filter.' : 'The app’s console output and errors show here while it runs.'}</p>
        )}
        {shown.map((e, i) => <Entry key={`${e.timestamp}-${i}`} entry={e} timestamps={timestamps} />)}
      </div>
    </div>
  );
}

const Entry = memo(function Entry({ entry, timestamps }: { entry: LogLine; timestamps: boolean }) {
  const frames = entry.level === 'error' ? entry.stack.filter((f) => f.projectSource).slice(0, MAX_FRAMES) : [];
  return (
    <div className={`log-entry level-${entry.level}`}>
      <div className="log-line">
        <Icon name={entry.level === 'error' ? 'error' : entry.level === 'warn' ? 'warning' : entry.level === 'info' ? 'info' : 'blank'} />
        {timestamps && <span className="log-time">{time(entry.timestamp)}</span>}
        <span className="log-text">{entry.text}</span>
        {entry.location && <Source frame={entry.location} />}
        {entry.level === 'error' && (
          <span className="log-actions">
            <button className="toolbar-button" title="Copy Error" aria-label="Copy Error" onClick={() => command('dockside.copyError', entry)}>
              <Icon name="copy" />
            </button>
            <button className="toolbar-button" title="Fix in Chat" aria-label="Fix in Chat" onClick={() => command('dockside.fixInChat', entry)}>
              <Icon name="sparkle" />
            </button>
          </span>
        )}
      </div>
      {frames.length > 0 && (
        <div className="log-stack">
          {frames.map((f, i) => (
            <div key={i} className="log-frame">
              <span className="muted-inline">at {f.functionName || '(anonymous)'}</span> <Source frame={f} />
            </div>
          ))}
        </div>
      )}
    </div>
  );
});

function Source({ frame }: { frame: Frame }) {
  const label = `${frame.file.split('/').pop()}:${frame.line}`;
  if (!frame.projectSource) return <span className="log-source muted-inline">{label}</span>;
  return (
    <a className="log-source" href="#" title={`${frame.file}:${frame.line}`} onClick={(e) => {
      e.preventDefault();
      command('dockside.openSource', frame.file, frame.line, frame.column);
    }}>{label}</a>
  );
}

function time(ms: number): string {
  const d = new Date(ms);
  const pad = (n: number, w = 2) => String(n).padStart(w, '0');
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`;
}
