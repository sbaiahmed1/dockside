// The Timeline tab (docs/vscode/understand/timeline.md; the plugin's TimelinePanel): Capture freezes the instant
// replay and every event of the same time. The frame shown follows the cursor, which a drag along the lanes moves;
// the event list and the selected event's details sit beside the frame, the lanes under them, with the JS calls of a
// CPU recording at the bottom. Ctrl/⌘ + wheel zooms, the wheel pans, double-click opens the code or request.
import { useEffect, useMemo, useRef, useState } from 'react';
import type { CpuState, TimelineCaptureInfo, TimelineEventView } from '../../src/protocol/generated';
import {
  ago, clip, CPU_COLORS, eventAt, frameAt, openAction, pan, shownLanes, spanBoxes, statusText, timeAt, xOf, zoom, zoomTo, type View,
} from '../../src/timeline/lanes';
import { command, on, onRaw, request } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';
import { revealRequest } from '../reveal';

const LABEL_W = 92;
const AXIS_H = 18;
const LANE_H = 20;
const CPU_ROW_H = 6;
const CPU_ROWS = 14;

const LANE_COLORS: Record<string, string> = {
  input: '--vscode-charts-purple', route: '--vscode-charts-green', app: '--vscode-charts-blue', log: '--vscode-descriptionForeground',
  network: '--vscode-charts-blue', state: '--vscode-charts-orange', js: '--vscode-charts-yellow', performance: '--vscode-charts-orange',
  error: '--vscode-charts-red',
};

export function TimelineView({ active }: { active: boolean }) {
  const [capture, setCapture] = useState<TimelineCaptureInfo | undefined>();
  const [view, setView] = useState<View>({ from: 0, to: 1 });
  const [cursor, setCursor] = useState(0);
  const [selected, setSelected] = useState<TimelineEventView | undefined>();
  const [cpu, setCpu] = useState<CpuState>({ recording: false });
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | undefined>();

  const show = (c: TimelineCaptureInfo) => {
    setCapture(c);
    setView({ from: c.start, to: c.end });
    setCursor(c.end);
    setSelected(undefined);
  };

  useEffect(() => {
    // The first time the tab is shown with no capture yet, it captures, as the plugin's tab does.
    void request('timeline.current', {}).then((r) => (r.capture ? show(r.capture) : captureNow()), () => undefined);
    void request('cpu.getState', {}).then(setCpu, () => undefined);
    const offs = [on('timeline/captured', show), on('cpu/state', setCpu)];
    return () => offs.forEach((off) => off());
  }, []);

  const captureNow = async () => {
    setBusy(true);
    setMessage(undefined);
    try {
      if (cpu.recording) {
        const stopped = await request('cpu.stop', {});
        if (!stopped.ok) setMessage(stopped.error ?? 'The CPU profile could not be read.');
      }
      show(await request('timeline.capture', {}));
    } catch (e) {
      setMessage((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const recordCpu = async () => {
    setMessage(undefined);
    const started = await request('cpu.start', {}).catch((e: Error) => ({ ok: false, error: e.message }));
    if (!started.ok) setMessage(started.error ?? 'Profiling could not start.');
    else setMessage('Profiling the JS thread. Reproduce the problem, then Stop and Capture.');
  };

  const zoomBy = (factor: number) => capture && setView((v) => zoom(v, factor, Math.min(v.to, Math.max(v.from, cursor)), capture.start, capture.end));
  const whole = () => capture && setView({ from: capture.start, to: capture.end });

  useEffect(() => onRaw('view/timeline', (p) => {
    const how = (p as { action: string }).action;
    if (how === 'zoomIn') zoomBy(2);
    else if (how === 'zoomOut') zoomBy(0.5);
    else if (how === 'whole') whole();
  }));

  const open = (e: TimelineEventView) => {
    const action = openAction(e);
    if (!action || !capture) return;
    if (action.kind === 'zoom') setView(zoomTo(action.from, action.to, capture.start, capture.end));
    else if (action.kind === 'code') command('dockside.openSource', action.file, action.line, action.column);
    else revealRequest(action.id);
  };

  const pick = (e: TimelineEventView) => {
    setSelected(e);
    setCursor(e.time);
  };

  return (
    <div className="timeline">
      <div className="toolbar">
        <button title="Freeze the last 30 seconds: the replay and every event" disabled={busy} onClick={() => void captureNow()}>
          <Icon name={busy ? 'loading' : 'record'} spin={busy} /> {cpu.recording ? 'Stop and Capture' : 'Capture'}
        </button>
        <button title="Profile the JS thread until Stop and Capture, then show its calls under the lanes" disabled={busy || cpu.recording} onClick={() => void recordCpu()}>
          <Icon name="pulse" /> Record with CPU Profile
        </button>
        <button title="Save this capture as one HTML file to share" disabled={!capture} onClick={() => command('dockside.exportBugReport')}>
          <Icon name="export" /> Export Bug Report…
        </button>
        <span className="spacer" />
        <ToolbarButton icon="zoom-in" title="Zoom In" disabled={!capture} onClick={() => zoomBy(2)} />
        <ToolbarButton icon="zoom-out" title="Zoom Out" disabled={!capture} onClick={() => zoomBy(0.5)} />
        <ToolbarButton icon="screen-full" title="Whole Capture" disabled={!capture} onClick={whole} />
      </div>
      <p className="status muted" role="status">
        {message ?? (capture ? statusText(capture) : 'Capture freezes the last 30 seconds of the app: what the screen showed, and every tap, route, log, request and error.')}
      </p>
      {capture && (
        <>
          <div className="timeline-top">
            <Frame capture={capture} cursor={cursor} active={active} />
            <div className="timeline-side">
              <EventList capture={capture} cursor={cursor} selected={selected} onPick={pick} onOpen={open} />
              <Details capture={capture} event={selected} onOpen={open} />
            </div>
          </div>
          <Lanes capture={capture} view={view} setView={setView} cursor={cursor} setCursor={setCursor} selected={selected} onPick={pick} onOpen={open} />
        </>
      )}
    </div>
  );
}

/** The replay frame at the cursor, fetched once and kept for this capture. */
function Frame({ capture, cursor, active }: { capture: TimelineCaptureInfo; cursor: number; active: boolean }) {
  const cache = useRef(new Map<number, string>());
  const [src, setSrc] = useState<string | undefined>();
  const wanted = frameAt(capture.frames, cursor);
  useEffect(() => cache.current.clear(), [capture.captureId]);
  useEffect(() => {
    if (wanted === undefined || !active) return;
    const kept = cache.current.get(wanted);
    if (kept) return setSrc(kept);
    let current = true;
    void request('timeline.frame', { captureId: capture.captureId, index: wanted }).then((f) => {
      const url = `data:image/jpeg;base64,${f.jpegBase64}`;
      cache.current.set(wanted, url);
      if (current) setSrc(url);
    }, () => undefined);
    return () => { current = false; };
  }, [capture.captureId, wanted, active]);
  return (
    <div className="timeline-frame">
      {wanted === undefined ? <p className="muted">No replay: the device was not shown during these seconds.</p> : src && <img src={src} alt={`The screen at ${ago(cursor, capture.end)}`} />}
      <span className="muted">{ago(cursor, capture.end)}</span>
    </div>
  );
}

function EventList({ capture, cursor, selected, onPick, onOpen }: { capture: TimelineCaptureInfo; cursor: number; selected?: TimelineEventView; onPick(e: TimelineEventView): void; onOpen(e: TimelineEventView): void }) {
  const list = useRef<HTMLUListElement>(null);
  useEffect(() => list.current?.querySelector('.selected')?.scrollIntoView({ block: 'nearest' }), [selected]);
  return (
    <ul className="timeline-events" ref={list} role="listbox" aria-label="Events">
      {capture.events.map((e, i) => (
        <li key={i} role="option" aria-selected={e === selected} className={[e === selected ? 'selected' : '', e.warning ? 'warning' : '', e.time > cursor ? 'later' : ''].join(' ')}
          title={e.detail ?? e.title} onClick={() => onPick(e)} onDoubleClick={() => onOpen(e)}>
          <span className="time">{ago(e.time, capture.end)}</span>
          <span className="lane">{e.laneLabel}</span>
          {e.warning && <Icon name="warning" />}
          <span className="title">{e.title}</span>
        </li>
      ))}
    </ul>
  );
}

function Details({ capture, event, onOpen }: { capture: TimelineCaptureInfo; event?: TimelineEventView; onOpen(e: TimelineEventView): void }) {
  if (!event) return <div className="timeline-details muted">Select an event to see its details.</div>;
  const action = openAction(event);
  const length = event.end ? ` for ${Math.round(event.end - event.time)} ms` : '';
  return (
    <div className="timeline-details">
      <strong>{event.title}</strong>
      <span className="muted">{event.laneLabel}, {ago(event.time, capture.end)}{length}</span>
      {event.detail && <pre>{event.detail}</pre>}
      {action && (
        <button onClick={() => onOpen(event)}>
          {action.kind === 'code' ? `Open ${action.file.split('/').pop()}:${action.line}` : action.kind === 'request' ? 'Show in Network' : 'Zoom to It'}
        </button>
      )}
    </div>
  );
}

interface LanesProps {
  capture: TimelineCaptureInfo;
  view: View;
  setView(v: View | ((v: View) => View)): void;
  cursor: number;
  setCursor(t: number): void;
  selected?: TimelineEventView;
  onPick(e: TimelineEventView): void;
  onOpen(e: TimelineEventView): void;
}

function Lanes({ capture, view, setView, cursor, setCursor, selected, onPick, onOpen }: LanesProps) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [width, setWidth] = useState(600);
  const [hover, setHover] = useState<string | undefined>();
  const lanes = useMemo(() => shownLanes(capture.events), [capture]);
  const cpuRows = capture.cpu ? Math.min(CPU_ROWS, 1 + Math.max(0, ...capture.cpu.spans.map((s) => s.depth))) : 0;
  const height = AXIS_H + lanes.length * LANE_H + (cpuRows ? 6 + cpuRows * CPU_ROW_H : 0) + 2;
  const plotW = Math.max(10, width - LABEL_W);

  useEffect(() => {
    const el = canvas.current?.parentElement;
    if (!el) return;
    const observer = new ResizeObserver(() => setWidth(el.clientWidth));
    observer.observe(el);
    setWidth(el.clientWidth);
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    const c = canvas.current;
    if (!c) return;
    const ratio = window.devicePixelRatio || 1;
    c.width = width * ratio;
    c.height = height * ratio;
    const g = c.getContext('2d')!;
    g.scale(ratio, ratio);
    draw(g, { capture, view, cursor, selected, lanes, cpuRows, width, height, plotW });
  }, [capture, view, cursor, selected, lanes, cpuRows, width, height, plotW]);

  // Where the pointer is: a lane's event, a CPU call, or the axis.
  const hit = (x: number, y: number): { event?: TimelineEventView; call?: number } => {
    const px = x - LABEL_W;
    const row = Math.floor((y - AXIS_H) / LANE_H);
    if (row >= 0 && row < lanes.length) return { event: eventAt(capture.events, lanes[row].lane, view, plotW, px) };
    const cpuTop = AXIS_H + lanes.length * LANE_H + 6;
    if (capture.cpu && y >= cpuTop) {
      const depth = Math.floor((y - cpuTop) / CPU_ROW_H);
      const box = spanBoxes(capture.cpu, view, plotW).find((b) => b.depth === depth && px >= b.x && px <= b.x + b.width);
      return { call: box?.frame };
    }
    return {};
  };

  const local = (e: { clientX: number; clientY: number }) => {
    const r = canvas.current!.getBoundingClientRect();
    return { x: e.clientX - r.left, y: e.clientY - r.top };
  };

  const scrubTo = (x: number) => setCursor(Math.min(capture.end, Math.max(capture.start, timeAt(view, plotW, x - LABEL_W))));

  const onMouseDown = (e: React.MouseEvent) => {
    if (e.button !== 0) return;
    const p = local(e);
    const found = hit(p.x, p.y).event;
    if (found) onPick(found);
    else scrubTo(p.x);
    const move = (m: MouseEvent) => scrubTo(local(m).x);
    const up = () => {
      window.removeEventListener('mousemove', move);
      window.removeEventListener('mouseup', up);
    };
    window.addEventListener('mousemove', move);
    window.addEventListener('mouseup', up);
  };

  const onDoubleClick = (e: React.MouseEvent) => {
    const p = local(e);
    const { event, call } = hit(p.x, p.y);
    if (event) onOpen(event);
    else if (call !== undefined && capture.cpu) {
      const f = capture.cpu.frames[call];
      if (f.file.startsWith('/')) command('dockside.openSource', f.file, Math.max(1, f.line), f.column);
    }
  };

  const onMouseMove = (e: React.MouseEvent) => {
    const p = local(e);
    const { event, call } = hit(p.x, p.y);
    const f = call !== undefined ? capture.cpu?.frames[call] : undefined;
    setHover(event ? `${ago(event.time, capture.end)}  ${event.title}` : f ? `${f.label}${f.where ? `  ${f.where}` : ''}` : undefined);
  };

  const onWheel = (e: React.WheelEvent) => {
    const at = timeAt(view, plotW, local(e).x - LABEL_W);
    if (e.ctrlKey || e.metaKey) setView((v) => zoom(v, e.deltaY < 0 ? 1.25 : 0.8, at, capture.start, capture.end));
    else {
      const delta = Math.abs(e.deltaX) > Math.abs(e.deltaY) ? e.deltaX : e.deltaY;
      setView((v) => pan(v, (delta / plotW) * (v.to - v.from), capture.start, capture.end));
    }
  };

  return (
    <div className="timeline-lanes" title={hover}>
      <canvas ref={canvas} style={{ width, height }} aria-label="Event lanes: drag to scrub" onMouseDown={onMouseDown} onDoubleClick={onDoubleClick}
        onMouseMove={onMouseMove} onMouseLeave={() => setHover(undefined)} onWheel={onWheel} />
    </div>
  );
}

interface DrawArgs {
  capture: TimelineCaptureInfo;
  view: View;
  cursor: number;
  selected?: TimelineEventView;
  lanes: { lane: string; label: string }[];
  cpuRows: number;
  width: number;
  height: number;
  plotW: number;
}

function css(name: string, fallback: string): string {
  return getComputedStyle(document.body).getPropertyValue(name).trim() || fallback;
}

function draw(g: CanvasRenderingContext2D, a: DrawArgs) {
  const fg = css('--vscode-foreground', '#ccc');
  const muted = css('--vscode-descriptionForeground', '#999');
  const grid = css('--vscode-panel-border', '#444');
  const warn = css('--vscode-charts-red', '#f14c4c');
  const accent = css('--vscode-focusBorder', '#007fd4');
  const font = css('--vscode-font-family', 'sans-serif');
  const light = document.body.classList.contains('vscode-light');
  g.clearRect(0, 0, a.width, a.height);
  g.font = `11px ${font}`;
  g.textBaseline = 'middle';
  const x = (t: number) => LABEL_W + xOf(a.view, a.plotW, t);

  // The axis: seconds before the capture's end, about every 90 px.
  const span = a.view.to - a.view.from;
  const step = [100, 200, 500, 1000, 2000, 5000, 10_000].find((s) => (s / span) * a.plotW >= 90) ?? 10_000;
  g.strokeStyle = grid;
  g.fillStyle = muted;
  for (let t = a.capture.end - Math.ceil((a.capture.end - a.view.from) / step) * step; t <= a.view.to; t += step) {
    if (t < a.view.from) continue;
    g.beginPath();
    g.moveTo(x(t) + 0.5, AXIS_H - 4);
    g.lineTo(x(t) + 0.5, a.height);
    g.globalAlpha = 0.35;
    g.stroke();
    g.globalAlpha = 1;
    g.fillText(ago(t, a.capture.end), x(t) + 3, AXIS_H / 2);
  }

  a.lanes.forEach(({ lane, label }, row) => {
    const top = AXIS_H + row * LANE_H;
    g.fillStyle = muted;
    g.fillText(clip(label, 13), 4, top + LANE_H / 2);
    const color = css(LANE_COLORS[lane] ?? '--vscode-foreground', fg);
    g.save();
    g.beginPath();
    g.rect(LABEL_W, top, a.plotW, LANE_H);
    g.clip();
    let freeFrom = -Infinity;
    for (const e of a.capture.events) {
      if (e.lane !== lane) continue;
      const x0 = x(e.time);
      const x1 = e.end ? Math.max(x0 + 2, x(e.end)) : x0;
      if (x1 < LABEL_W - 4 || x0 > a.width + 4) continue;
      g.fillStyle = e.warning ? warn : color;
      if (e.end) g.fillRect(x0, top + 5, x1 - x0, LANE_H - 10);
      else {
        g.beginPath();
        g.arc(x0, top + LANE_H / 2, 3.5, 0, Math.PI * 2);
        g.fill();
      }
      if (e === a.selected) {
        g.strokeStyle = accent;
        g.lineWidth = 2;
        g.strokeRect(x0 - 5, top + 2, x1 - x0 + 10, LANE_H - 4);
        g.lineWidth = 1;
      }
      // A label where there is room before the next event's.
      const labelX = (e.end ? x1 : x0) + 6;
      if (labelX >= freeFrom) {
        const room = Math.floor((a.width - labelX) / 6);
        const text = clip(e.title, Math.min(40, room));
        g.fillStyle = fg;
        g.globalAlpha = 0.8;
        g.fillText(text, labelX, top + LANE_H / 2);
        g.globalAlpha = 1;
        freeFrom = labelX + g.measureText(text).width + 8;
      }
    }
    g.restore();
  });

  if (a.capture.cpu && a.cpuRows) {
    const top = AXIS_H + a.lanes.length * LANE_H + 6;
    g.fillStyle = muted;
    g.fillText('JS calls', 4, top + (a.cpuRows * CPU_ROW_H) / 2);
    for (const b of spanBoxes(a.capture.cpu, a.view, a.plotW)) {
      if (b.depth >= a.cpuRows) continue;
      const kind = a.capture.cpu.frames[b.frame]?.kind ?? 'other';
      g.fillStyle = (CPU_COLORS[kind] ?? CPU_COLORS.other)[light ? 0 : 1];
      g.fillRect(LABEL_W + b.x, top + b.depth * CPU_ROW_H, Math.max(1, b.width - 0.5), CPU_ROW_H - 1);
    }
  }

  // The cursor: the time of the frame shown.
  const cx = x(a.cursor);
  if (cx >= LABEL_W && cx <= a.width) {
    g.strokeStyle = accent;
    g.lineWidth = 1.5;
    g.beginPath();
    g.moveTo(cx, 0);
    g.lineTo(cx, a.height);
    g.stroke();
    g.lineWidth = 1;
  }
}
