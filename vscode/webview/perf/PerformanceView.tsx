// The Performance tab (docs/vscode/understand/performance.md; the plugin's PerformancePanel): Record samples the app
// every second into four charts (the last two minutes); below them, Slow commits, the render profile (Renders), heap
// growth (Memory), launch times (Startup) and the CPU flame graph (cpu-profiler.md). Double-clicking a component, a
// leak or a function opens its code. The data is the daemon's, so the palette commands and agents fill the same tab.
import { useEffect, useMemo, useRef, useState } from 'react';
import type {
  CpuProfileView, CpuState, HeapCompared, PerfPointInfo, PerfState, RenderProfileInfo, SlowCommitInfo, StartupRunInfo,
} from '../../src/protocol/generated';
import {
  barAt, barLabel, canOpen, childrenOf, CPU_COLORS, frameOf, functionTimes, layout, rowsOf, statusText, tooltip, whereOf, zoomOnClick, type Bar,
} from '../../src/perf/flame';
import {
  CHARTS, growthText, heldBy, keptBy, legend, mergePoints, mergeSlow, polyline, reasonsText, rendersText, SHOWN, slowSite, slowText, startupText,
  topOf, trend, type ChartDef,
} from '../../src/perf/charts';
import { clip } from '../../src/timeline/lanes';
import { command, on, request } from '../bus';
import { Icon } from '../Toolbar';

const ROW_H = 18;

type Tab = 'slow' | 'renders' | 'memory' | 'startup' | 'cpu';
const TABS: [Tab, string][] = [['slow', 'Slow commits'], ['renders', 'Renders'], ['memory', 'Memory'], ['startup', 'Startup'], ['cpu', 'CPU']];

export function PerformanceView({ active }: { active: boolean }) {
  const [perf, setPerf] = useState<PerfState>({ running: false, profiling: false, outlines: false });
  const [points, setPoints] = useState<PerfPointInfo[]>([]);
  const [slow, setSlow] = useState<SlowCommitInfo[]>([]);
  const [renders, setRenders] = useState<RenderProfileInfo | undefined>();
  const [heap, setHeap] = useState<HeapCompared | undefined>();
  const [runs, setRuns] = useState<StartupRunInfo[]>([]);
  const [cpu, setCpu] = useState<CpuState>({ recording: false });
  const [profile, setProfile] = useState<CpuProfileView | undefined>();
  const [tab, setTab] = useState<Tab>('slow');
  const [note, setNote] = useState<string | undefined>();

  useEffect(() => {
    void request('perf.snapshot', {}).then((s) => {
      setPerf(s);
      setPoints(s.points);
      setSlow(s.slow);
      setRenders(s.profile ?? undefined);
      if (s.growth) setHeap({ growth: s.growth });
    }, () => undefined);
    void request('startup.list', {}).then((r) => setRuns(r.runs), () => undefined);
    const readCpu = (show: boolean) => void request('cpu.current', {}).then((c) => {
      setProfile(c.profile ?? undefined);
      if (show && c.profile) setTab('cpu');
    }, () => undefined);
    readCpu(false);
    void request('cpu.getState', {}).then(setCpu, () => undefined);
    const offs = [
      on('perf/state', setPerf),
      on('perf/points', (e) => setPoints((p) => mergePoints(p, e))),
      on('perf/slow', (e) => setSlow((s) => mergeSlow(s, e))),
      on('perf/profile', (p) => {
        setRenders(p);
        setTab('renders');
      }),
      on('memory/growth', (h) => {
        setHeap(h);
        setTab('memory');
      }),
      on('startup/run', (r) => setRuns((rs) => [...rs, r].slice(-50))),
      on('cpu/profile', () => readCpu(true)),
      on('cpu/state', setCpu),
    ];
    return () => offs.forEach((off) => off());
  }, []);

  const openSite = (site: unknown, name: string) => {
    if (!site) return;
    setNote(undefined);
    void request('perf.openSite', { site, name }).then((r) => setNote(r.opened ? undefined : r.error ?? undefined), (e: Error) => setNote(e.message));
  };

  const shown = points.slice(-SHOWN);
  const slowNewest = useMemo(() => [...slow].reverse(), [slow]);
  const runsNewest = useMemo(() => [...runs].reverse(), [runs]);
  return (
    <div className="performance">
      <div className="toolbar">
        {perf.running
          ? <button title="Stop sampling" onClick={() => command('dockside.stopPerformanceRecording')}><Icon name="debug-stop" /> Stop</button>
          : <button title="Sample the app's performance every second" onClick={() => command('dockside.startPerformanceRecording')}><Icon name="record" /> Record</button>}
        {perf.profiling
          ? <button title="Stop recording renders and show why each component rendered" onClick={() => command('dockside.stopRenderProfile')}><Icon name="debug-stop" /> Stop Profiling</button>
          : <button title="Record every render and why it happened; stop to see the results" onClick={() => command('dockside.profileRenders')}><Icon name="symbol-event" /> Profile Renders</button>}
        {cpu.recording
          ? <button title="Stop sampling and show where the time went" onClick={() => command('dockside.stopCpuProfile')}><Icon name="debug-stop" /> Stop CPU Profile</button>
          : <button title="Sample where the JavaScript thread spends its time" onClick={() => command('dockside.startCpuProfile')}><Icon name="pulse" /> Profile CPU</button>}
        <button title="Open a .cpuprofile saved by Dockside or Chrome DevTools" onClick={() => command('dockside.openCpuProfile')}><Icon name="folder-opened" /> Open CPU Profile…</button>
        <button title="Snapshot the JS heap now, to compare with later (after using the app)" onClick={() => command('dockside.takeHeapBaseline')}><Icon name="database" /> Take Heap Baseline</button>
        <button title="Snapshot the JS heap again: objects created since the baseline and still alive, and what holds them" onClick={() => command('dockside.compareHeap')}><Icon name="diff" /> Compare Heap</button>
        <button title="Clear the graphs and slow commits" disabled={!points.length && !slow.length} onClick={() => command('dockside.clearPerformance')}><Icon name="clear-all" /> Clear</button>
      </div>
      <div className="perf-charts">
        {CHARTS.map((def) => <Chart key={def.title} def={def} shown={shown} active={active} />)}
      </div>
      <div className="tab-row" role="tablist" aria-label="Performance results">
        {TABS.map(([t, title]) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>{title}</button>
        ))}
      </div>
      {note && <p className="status muted" role="status">{note}</p>}
      <div role="tabpanel" className="perf-panel">
        {tab === 'slow' && (
          <ul className="perf-list" aria-label="Slow commits">
            {!slowNewest.length && <li className="empty muted">Commits slower than a frame (16 ms) appear here while recording</li>}
            {slowNewest.map((c, i) => {
              const site = slowSite(c);
              return (
                <li key={`${c.time}-${i}`} title={site ? `Double-click to open ${site.name}` : undefined} onDoubleClick={() => site && openSite(site.site, site.name)}>
                  {slowText(c)}
                </li>
              );
            })}
          </ul>
        )}
        {tab === 'renders' && (
          <ul className="perf-list two-line" aria-label="Render profile">
            {!renders && <li className="empty muted">Profile Renders, use the app, then Stop Profiling: each component's renders and why</li>}
            {renders && <li className="summary muted">{`${renders.seconds.toFixed(1)} s, ${renders.commits} commits`}</li>}
            {renders?.components.map((c) => (
              <li key={c.id} title={c.site ? 'Double-click to open' : undefined} onDoubleClick={() => openSite(c.site, c.name)}>
                <div><strong>{c.name}</strong> {rendersText(c)}</div>
                <div className="muted indent">{reasonsText(c.reasons)}</div>
              </li>
            ))}
          </ul>
        )}
        {tab === 'memory' && (
          <ul className="perf-list two-line" aria-label="Heap growth">
            {!heap?.growth && <li className="empty muted">Take Heap Baseline, use the app (open and close a screen), then Compare Heap</li>}
            {heap?.summary && <li className="summary muted">{heap.summary}</li>}
            {heap?.growth?.length === 0 && <li className="empty muted">Nothing created since the baseline is still alive.</li>}
            {heap?.growth?.map((g, i) => {
              const held = heldBy(g);
              const kept = keptBy(g);
              return (
                <li key={i} title={g.site ? 'Double-click to open the function that keeps them' : undefined}
                  onDoubleClick={() => g.site && command('dockside.openSource', g.site.file, g.site.line, g.site.column)}>
                  <div><strong>{g.group}</strong> {growthText(g)}</div>
                  {held && <div className="muted indent">{held}</div>}
                  {kept && <div className="muted indent">{kept}</div>}
                </li>
              );
            })}
          </ul>
        )}
        {tab === 'startup' && (
          <ul className="perf-list two-line" aria-label="Startup times">
            {!runsNewest.length && <li className="empty muted">Each launch from Dockside (Run App) is timed here</li>}
            {runsNewest.map((r) => {
              const t = startupText(r);
              const change = trend(r.ratio);
              return (
                <li key={r.time}>
                  <div><strong>{t.title}</strong>{change && <span className={change.warn ? 'warn' : 'muted'}>  {change.text}</span>}</div>
                  <div className="muted indent">{t.parts}</div>
                </li>
              );
            })}
          </ul>
        )}
        {tab === 'cpu' && <CpuTab state={cpu} profile={profile} active={active} />}
      </div>
    </div>
  );
}

/** One chart: one or two series over the last two minutes, the last values in its legend. */
function Chart({ def, shown, active }: { def: ChartDef; shown: PerfPointInfo[]; active: boolean }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [width, setWidth] = useState(200);
  const height = 72;
  useEffect(() => {
    const el = canvas.current?.parentElement;
    if (!el) return;
    const observer = new ResizeObserver(() => setWidth(Math.max(40, el.clientWidth - 2)));
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const light = document.body.classList.contains('vscode-light') || document.body.classList.contains('vscode-high-contrast-light');
  const blue = css('--vscode-charts-blue', light ? '#3574F0' : '#548AF7');
  const orange = css('--vscode-charts-orange', light ? '#E08855' : '#E5A06A');
  useEffect(() => {
    const c = canvas.current;
    if (!c || !active) return;
    const ratio = window.devicePixelRatio || 1;
    c.width = width * ratio;
    c.height = height * ratio;
    const g = c.getContext('2d')!;
    g.scale(ratio, ratio);
    g.clearRect(0, 0, width, height);
    const top = topOf(def, shown);
    const series: [typeof def.series, string][] = [[def.series, blue]];
    if (def.series2) series.push([def.series2, orange]);
    g.lineWidth = 1.5;
    g.lineJoin = 'round';
    for (const [s, color] of series) {
      g.strokeStyle = color;
      const line = polyline(shown, s, top, width - 2, height - 4);
      if (!line.length) continue;
      g.beginPath();
      line.forEach((p, i) => (i ? g.lineTo(p.x + 1, p.y + 2) : g.moveTo(p.x + 1, p.y + 2)));
      if (line.length === 1) g.lineTo(line[0].x + 2, line[0].y + 2);
      g.stroke();
    }
  }, [def, shown, width, active, blue, orange]);
  const l = legend(def, shown[shown.length - 1]);
  return (
    <div className="perf-chart">
      <div className="legend"><span style={{ color: blue }}>{l.first}</span>{l.second && <span style={{ color: orange }}>{l.second}</span>}</div>
      <canvas ref={canvas} style={{ width, height }} aria-label={[l.first, l.second].filter(Boolean).join(', ')} />
    </div>
  );
}

/** The CPU tab (cpu-profiler.md): the flame graph, the functions by self time under it. */
function CpuTab({ state, profile, active }: { state: CpuState; profile: CpuProfileView | undefined; active: boolean }) {
  const [zoom, setZoom] = useState<number[]>([0]);
  useEffect(() => setZoom([0]), [profile]);
  const open = (frame: number) => {
    const f = profile?.frames[frame];
    if (f && canOpen(f)) command('dockside.openSource', f.file, Math.max(1, f.line), f.column);
  };
  const rootTotal = profile?.nodes[0]?.totalMs ?? 0;
  return (
    <div className="cpu-tab">
      <div className="toolbar">
        <p className="status muted" role="status">{statusText(state, profile)}</p>
        <span className="spacer" />
        <button disabled={!profile || zoom.length < 2} onClick={() => setZoom([0])}>Whole Profile</button>
        <button title="Show the saved .cpuprofile file" disabled={!profile?.file} onClick={() => command('dockside.revealCpuProfile')}>Show File</button>
      </div>
      {profile && profile.nodes.length > 0 && (
        <>
          <FlameGraph profile={profile} zoom={zoom} setZoom={setZoom} onOpen={open} active={active} />
          <ul className="cpu-functions" role="listbox" aria-label="Functions by self time">
            {profile.functions.map((fn, i) => {
              const f = profile.frames[fn.frame];
              return (
                <li key={i} role="option" aria-selected={false} title={canOpen(f) ? 'Double-click to open' : undefined} onDoubleClick={() => open(fn.frame)}>
                  <span className="times">{functionTimes(fn, rootTotal)}</span>
                  <strong>{f.label}</strong>
                  <span className="muted">{whereOf(f)}</span>
                </li>
              );
            })}
          </ul>
        </>
      )}
    </div>
  );
}

interface FlameProps {
  profile: CpuProfileView;
  zoom: number[];
  setZoom(z: number[]): void;
  onOpen(frame: number): void;
  active: boolean;
}

function FlameGraph({ profile, zoom, setZoom, onOpen, active }: FlameProps) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [width, setWidth] = useState(600);
  const [hovered, setHovered] = useState<number | undefined>();
  const children = useMemo(() => childrenOf(profile), [profile]);
  const rows = useMemo(() => rowsOf(children, zoom), [children, zoom]);
  const bars = useMemo(() => layout(profile, children, zoom, width), [profile, children, zoom, width]);
  const height = rows * ROW_H + 4;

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
    if (!c || !active) return;
    const ratio = window.devicePixelRatio || 1;
    c.width = width * ratio;
    c.height = height * ratio;
    const g = c.getContext('2d')!;
    g.scale(ratio, ratio);
    draw(g, profile, bars, hovered, width, height);
  }, [profile, bars, hovered, width, height, active]);

  const barOf = (e: React.MouseEvent): Bar | undefined => {
    const r = canvas.current!.getBoundingClientRect();
    return barAt(bars, ROW_H, e.clientX - r.left, e.clientY - r.top);
  };

  const hover = hovered !== undefined ? tooltip(profile, hovered) : undefined;
  return (
    <div className="cpu-flame" title={hover}>
      <canvas ref={canvas} style={{ width, height }} aria-label="Flame graph: click a bar to zoom in, double-click to open its code"
        onMouseMove={(e) => setHovered(barOf(e)?.node)} onMouseLeave={() => setHovered(undefined)}
        onClick={(e) => {
          const b = barOf(e);
          if (b && e.detail === 1) setZoom(zoomOnClick(zoom, children, b.node));
        }}
        onDoubleClick={(e) => {
          const b = barOf(e);
          if (b) onOpen(profile.nodes[b.node].frame);
        }} />
    </div>
  );
}

function css(name: string, fallback: string): string {
  return getComputedStyle(document.body).getPropertyValue(name).trim() || fallback;
}

function draw(g: CanvasRenderingContext2D, p: CpuProfileView, bars: Bar[], hovered: number | undefined, width: number, height: number) {
  const light = document.body.classList.contains('vscode-light') || document.body.classList.contains('vscode-high-contrast-light');
  g.clearRect(0, 0, width, height);
  g.font = `11px ${css('--vscode-font-family', 'sans-serif')}`;
  g.textBaseline = 'middle';
  const charW = g.measureText('m').width || 7;
  for (const b of bars) {
    const f = frameOf(p, b.node);
    const x = Math.floor(b.x);
    const w = Math.max(1, Math.floor(b.x + b.width) - x - 1);
    const y = b.row * ROW_H;
    g.globalAlpha = b.faded ? 0.45 : 1;
    g.fillStyle = (CPU_COLORS[f.kind] ?? CPU_COLORS.other)[light ? 0 : 1];
    g.fillRect(x, y, w, ROW_H - 1);
    if (b.node === hovered) {
      g.fillStyle = light ? 'rgba(255,255,255,0.35)' : 'rgba(255,255,255,0.18)';
      g.fillRect(x, y, w, ROW_H - 1);
    }
    g.globalAlpha = 1;
    if (w > 24) {
      g.fillStyle = light ? '#1E1E1E' : '#EDEDED';
      g.fillText(clip(barLabel(f), Math.floor((w - 6) / charW)), x + 3, y + ROW_H / 2);
    }
  }
}
