// The Performance tab's charts and list texts (docs/vscode/understand/performance.md), as the plugin's
// PerformancePanel draws and words them. Pure, so the webview and the unit tests share them.
import type {
  HeapGrowthInfo, PerfPointInfo, PerfPoints, PerfSlow, ProfiledComponentInfo, RenderOutlineItem, SlowCommitInfo, StartupRunInfo,
} from '../protocol/generated';

/** The points the daemon keeps, and the last ones a chart shows (two minutes). */
export const MAX_POINTS = 600;
export const SHOWN = 120;

export type Series = (p: PerfPointInfo) => number | null | undefined;

export interface ChartDef {
  title: string;
  /** The scale's top; undefined: from the data. */
  max?: number;
  series: Series;
  title2?: string;
  series2?: Series;
}

export const CHARTS: ChartDef[] = [
  { title: 'JS frames/s', max: 60, series: (p) => p.jsFps, title2: 'UI frames/s', series2: (p) => p.uiFps },
  { title: 'Longest JS frame ms', series: (p) => p.longestFrameMs, title2: 'Janky UI frames %', series2: (p) => (p.jank == null ? null : p.jank * 100) },
  { title: 'CPU % (app process)', max: 100, series: (p) => p.cpu },
  { title: 'Memory MB', series: (p) => p.memoryMb, title2: 'JS heap MB', series2: (p) => p.heapMb },
];

const present = (v: number | null | undefined): v is number => typeof v === 'number' && Number.isFinite(v);

/** The top of a chart's scale: fixed where the chart has one, else 1.2 × the largest value shown (at least 1). */
export function topOf(def: ChartDef, shown: PerfPointInfo[]): number {
  if (def.max !== undefined) return def.max;
  const values = [...shown.map(def.series), ...(def.series2 ? shown.map(def.series2) : [])].filter(present);
  return Math.max(1, (values.length ? Math.max(...values) : 1) * 1.2);
}

/**
 * A series as a polyline in a [width] × [height] box: point i of the last [SHOWN] at x = i / (SHOWN - 1) of the width,
 * values clamped to the scale. Missing values are skipped, not breaks: the device's CPU and memory come with one point
 * of each second's batch, so a broken line would be dots.
 */
export function polyline(shown: PerfPointInfo[], series: Series, top: number, width: number, height: number): { x: number; y: number }[] {
  const line: { x: number; y: number }[] = [];
  shown.forEach((p, i) => {
    const v = series(p);
    if (!present(v)) return;
    line.push({ x: (i * width) / (SHOWN - 1), y: height - Math.min(1, Math.max(0, v / top)) * height });
  });
  return line;
}

export const valueText = (v: number | null | undefined) => (present(v) ? v.toFixed(0) : '–');

/** "JS frames/s 58" for the last point shown. */
export function legend(def: ChartDef, last: PerfPointInfo | undefined): { first: string; second?: string } {
  return {
    first: `${def.title} ${valueText(last && def.series(last))}`,
    second: def.title2 && def.series2 ? `${def.title2} ${valueText(last && def.series2(last))}` : undefined,
  };
}

/** New points after the last ones (or after a Clear), at most [MAX_POINTS]. */
export function mergePoints(points: PerfPointInfo[], e: PerfPoints): PerfPointInfo[] {
  return (e.reset ? e.points : [...points, ...e.points]).slice(-MAX_POINTS);
}

export function mergeSlow(slow: SlowCommitInfo[], e: PerfSlow): SlowCommitInfo[] {
  return (e.reset ? e.commits : [...slow, ...e.commits]).slice(-200);
}

const pad = (n: number) => String(n).padStart(2, '0');
export function clock(time: number): string {
  const d = new Date(time);
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** "10:42:07  120 ms  SlowList 118.2 ms  ·  Row 1.0 ms" */
export function slowText(c: SlowCommitInfo): string {
  return `${clock(c.time)}  ${c.ms.toFixed(0)} ms  ${c.components.map((x) => `${x.name} ${x.ms.toFixed(1)} ms`).join('  ·  ')}`;
}

/** The component a double-click on a slow commit opens: the slowest that has a site. */
export const slowSite = (c: SlowCommitInfo) => c.components.find((x) => x.site);

/** "12 renders · 3.4 ms (max 0.9)" */
export const rendersText = (c: ProfiledComponentInfo) => `${c.renders} renders · ${c.totalMs.toFixed(1)} ms (max ${c.maxMs.toFixed(1)})`;

/** "props: style ×3, hook 1 ×2", most frequent first. */
export function reasonsText(reasons: Record<string, number>): string {
  return Object.entries(reasons).sort((a, b) => b[1] - a[1]).map(([k, v]) => `${k} ×${v}`).join(', ');
}

/** "+1500 objects · 47 KB" */
export const growthText = (g: HeapGrowthInfo) => `+${g.count} objects · ${Math.floor(g.bytes / 1024)} KB`;

export const heldBy = (g: HeapGrowthInfo) => (g.path?.length ? `held by: ${g.path.join(' → ')}` : undefined);

export function keptBy(g: HeapGrowthInfo): string | undefined {
  if (!g.site) return undefined;
  return `kept by the function at ${g.site.file.split(/[\\/]/).pop()}:${g.site.line}`;
}

const ms = (v: number | null | undefined) => (present(v) ? `${v} ms` : '–');

/** "iPhone 17: 1840 ms to the first screen" and its parts. */
export function startupText(r: StartupRunInfo): { title: string; parts: string } {
  return {
    title: `${clock(r.time)} ${r.device}: ${ms(r.totalMs)} to the first screen`,
    parts: `native start ${ms(r.nativeMs)} · runtime and bundle load ${ms(r.bundleMs)} · app code to first screen ${ms(r.screenMs)}`,
  };
}

/** Over 20% slower than the median of the five runs before warns; over 20% faster says so; otherwise nothing. */
export function trend(ratio: number | null | undefined): { text: string; warn: boolean } | undefined {
  if (!present(ratio)) return undefined;
  if (ratio > 1.2) return { text: `⚠ ${Math.trunc((ratio - 1) * 100)}% slower than before`, warn: true };
  if (ratio < 0.8) return { text: `${Math.trunc((1 - ratio) * 100)}% faster than before`, warn: false };
  return undefined;
}

/** How long a re-render outline stays, fading (the plugin's RenderOutlineService.FADE_MILLIS). */
export const FADE_MS = 900;

export interface ShownOutline extends RenderOutlineItem {
  at: number;
}

/** The outlines still showing at [now], with their opacity; at most 400. */
export function fading(outlines: ShownOutline[], now: number): { outline: ShownOutline; opacity: number }[] {
  return outlines.filter((o) => now - o.at < FADE_MS).slice(-400).map((o) => ({ outline: o, opacity: Math.max(0, 1 - (now - o.at) / FADE_MS) }));
}
