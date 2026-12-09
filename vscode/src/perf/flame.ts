// The CPU tab's arithmetic (docs/vscode/understand/cpu-profiler.md), kept apart from the canvas so it is tested: the
// call tree from the daemon's flattened nodes, the flame graph's bars (as the plugin's FlameGraph.paintComponent),
// zooming, hit-testing and the texts.
import type { CpuFrameInfo, CpuFunctionInfo, CpuProfileView, CpuState } from '../protocol/generated';

/** Rows deeper than this are not drawn, as in the plugin. */
export const MAX_ROWS = 400;

/** Colours of the calls by kind, light and dark, as the plugin's cpuColor. */
export const CPU_COLORS: Record<string, [string, string]> = {
  gc: ['#E6A23C', '#8A6420'],
  engine: ['#C8C8C8', '#5A5A5A'],
  ours: ['#F08C5A', '#A4502A'],
  'react-native': ['#7FB3E0', '#2F5F8A'],
  react: ['#9FD3E8', '#2E6E80'],
  library: ['#B9A7DA', '#5B4A80'],
  other: ['#F2C46D', '#8A6D2A'],
};

/** Each node's children, in the order the daemon sent them (heaviest first). */
export function childrenOf(p: CpuProfileView): number[][] {
  const children: number[][] = p.nodes.map(() => []);
  p.nodes.forEach((n, i) => {
    if (n.parent >= 0) children[n.parent].push(i);
  });
  return children;
}

export function frameOf(p: CpuProfileView, node: number): CpuFrameInfo {
  return p.frames[p.nodes[node].frame];
}

function isRoot(f: CpuFrameInfo): boolean {
  return f.file === '' && (f.name === '(root)' || f.name === '[root]');
}

/** The nodes from under [from] down to [to], or none when [to] is not under it. */
export function pathFrom(children: number[][], from: number, to: number): number[] {
  const path: number[] = [];
  const find = (n: number): boolean => {
    if (n === to) return true;
    for (const c of children[n]) {
      path.push(c);
      if (find(c)) return true;
      path.pop();
    }
    return false;
  };
  return find(from) ? path : [];
}

/** The zoom path after a click on [node]: back to it when it is above the zoomed one, else down to it. */
export function zoomOnClick(zoom: number[], children: number[][], node: number): number[] {
  const at = zoom.indexOf(node);
  if (at >= 0) return zoom.slice(0, at + 1);
  return [...zoom, ...pathFrom(children, zoom[zoom.length - 1], node)];
}

/** How many rows the graph needs below [node], with the faded callers above it. */
export function rowsOf(children: number[][], zoom: number[]): number {
  const depth = (n: number, level: number): number => (level >= MAX_ROWS ? level : 1 + Math.max(0, ...children[n].map((c) => depth(c, level + 1))));
  return zoom.length - 1 + depth(zoom[zoom.length - 1], 0);
}

export interface Bar {
  node: number;
  x: number;
  width: number;
  row: number;
  faded: boolean;
}

/**
 * The bars for [width] px: the zoomed node's callers full width and faded, then the zoomed node full width with its
 * callees under it, each as wide as its share of the time. Under the root only the work is drawn: the time the
 * thread waited (most of a profile) would squeeze it into a corner. Bars under a pixel are left out.
 */
export function layout(p: CpuProfileView, children: number[][], zoom: number[], width: number): Bar[] {
  const bars: Bar[] = zoom.slice(0, -1).map((node, row) => ({ node, x: 0, width, row, faded: true }));
  const draw = (n: number, x: number, w: number, row: number) => {
    if (w < 1) return;
    bars.push({ node: n, x, width: w, row, faded: false });
    const node = p.nodes[n];
    if (node.totalMs <= 0 || row >= MAX_ROWS) return;
    const root = isRoot(frameOf(p, n));
    const kids = root ? children[n].filter((c) => frameOf(p, c).name !== '(idle)') : children[n];
    const whole = root ? kids.reduce((s, c) => s + p.nodes[c].totalMs, 0) : node.totalMs;
    if (whole <= 0) return;
    let cx = x;
    for (const c of kids) {
      const cw = (w * p.nodes[c].totalMs) / whole;
      if (cw >= 1) draw(c, cx, cw, row + 1);
      cx += cw;
    }
  };
  draw(zoom[zoom.length - 1], 0, width, zoom.length - 1);
  return bars;
}

/** The bar under the pointer (the last drawn, so the deepest). */
export function barAt(bars: Bar[], rowHeight: number, x: number, y: number): Bar | undefined {
  const row = Math.floor(y / rowHeight);
  for (let i = bars.length - 1; i >= 0; i--) {
    const b = bars[i];
    if (b.row === row && x >= b.x && x < b.x + b.width) return b;
  }
  return undefined;
}

/** Only a file on this machine can be opened (not the engine's own frames, not the bundle). */
export function canOpen(f: CpuFrameInfo): boolean {
  return f.file.startsWith('/');
}

/** Where a function is: "Hermes", "bundle line N", "library · file:line" or "file:line". */
export function whereOf(f: CpuFrameInfo): string {
  if (f.file === '') return 'Hermes';
  if (f.file.startsWith('http')) return `bundle line ${f.line}`;
  return f.library ? `${f.library} · ${f.where}` : f.where;
}

/** A bar's text: the name, then the file and line when it is on this machine. */
export function barLabel(f: CpuFrameInfo): string {
  return f.where && !f.file.startsWith('http') ? `${f.label}  ${f.where}` : f.label;
}

const ms = (v: number) => `${v.toFixed(1)} ms`;

export function tooltip(p: CpuProfileView, node: number): string {
  const f = frameOf(p, node);
  const n = p.nodes[node];
  const total = p.nodes[0]?.totalMs || 1;
  const where = f.file === '' ? 'Hermes' : f.file.startsWith('http') ? `bundle line ${f.line}` : `${f.file}:${f.line}`;
  return `${f.label}\n${where}\ntotal ${ms(n.totalMs)} (${((n.totalMs * 100) / total).toFixed(1)}%) · self ${ms(n.selfMs)}${canOpen(f) ? '\nDouble-click to open' : ''}`;
}

/** "12.3 ms self (40%) · 20.1 ms total", the share of the whole profile. */
export function functionTimes(fn: CpuFunctionInfo, rootTotalMs: number): string {
  const total = rootTotalMs > 0 ? rootTotalMs : 1;
  return `${ms(fn.selfMs)} self (${Math.round((fn.selfMs * 100) / total)}%) · ${ms(fn.totalMs)} total`;
}

export function statusText(state: CpuState, p: CpuProfileView | undefined): string {
  if (state.recording) return 'Profiling… use the app, then press Stop CPU Profile.';
  if (state.error) return state.error;
  if (!p) return 'Profile CPU, use the app, then stop: the functions that took the time appear here.';
  const total = p.nodes[0]?.totalMs ?? 0;
  const busy = total > 0 ? Math.round((p.busyMs * 100) / total) : 0;
  return `${(p.durationMs / 1000).toFixed(1)} s profiled, JS thread busy ${busy}%. Click a bar to zoom in, double-click to open the code.`;
}
