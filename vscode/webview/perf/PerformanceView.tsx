// The Performance tab (docs/vscode/understand/performance.md). For now its CPU section (cpu-profiler.md; the
// plugin's PerformancePanel.cpuPanel): Profile CPU, use the app, stop, and the flame graph shows where the JS thread
// spent its time, with the functions by self time under it. Click a bar to zoom in, click one above to zoom out,
// double-click a bar or a function to open its code.
import { useEffect, useMemo, useRef, useState } from 'react';
import type { CpuProfileView, CpuState } from '../../src/protocol/generated';
import {
  barAt, barLabel, canOpen, childrenOf, CPU_COLORS, frameOf, functionTimes, layout, rowsOf, statusText, tooltip, whereOf, zoomOnClick, type Bar,
} from '../../src/perf/flame';
import { clip } from '../../src/timeline/lanes';
import { command, on, request } from '../bus';
import { Icon } from '../Toolbar';

const ROW_H = 18;

export function PerformanceView({ active }: { active: boolean }) {
  const [profile, setProfile] = useState<CpuProfileView | undefined>();
  const [state, setState] = useState<CpuState>({ recording: false });
  const [zoom, setZoom] = useState<number[]>([0]);

  useEffect(() => {
    const read = () => void request('cpu.current', {}).then((c) => {
      setProfile(c.profile ?? undefined);
      setZoom([0]);
    }, () => undefined);
    read();
    void request('cpu.getState', {}).then(setState, () => undefined);
    const offs = [on('cpu/profile', read), on('cpu/state', setState)];
    return () => offs.forEach((off) => off());
  }, []);

  const open = (frame: number) => {
    const f = profile?.frames[frame];
    if (f && canOpen(f)) command('dockside.openSource', f.file, Math.max(1, f.line), f.column);
  };

  const rootTotal = profile?.nodes[0]?.totalMs ?? 0;
  return (
    <div className="performance">
      <div className="toolbar">
        {state.recording
          ? <button title="Stop sampling and show where the time went" onClick={() => command('dockside.stopCpuProfile')}><Icon name="debug-stop" /> Stop CPU Profile</button>
          : <button title="Sample where the JavaScript thread spends its time" onClick={() => command('dockside.startCpuProfile')}><Icon name="pulse" /> Profile CPU</button>}
        <button title="Open a .cpuprofile saved by Dockside or Chrome DevTools" onClick={() => command('dockside.openCpuProfile')}><Icon name="folder-opened" /> Open CPU Profile…</button>
        <span className="spacer" />
        <button disabled={!profile || zoom.length < 2} onClick={() => setZoom([0])}>Whole Profile</button>
        <button title="Show the saved .cpuprofile file" disabled={!profile?.file} onClick={() => command('dockside.revealCpuProfile')}>Show File</button>
      </div>
      <p className="status muted" role="status">{statusText(state, profile)}</p>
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
