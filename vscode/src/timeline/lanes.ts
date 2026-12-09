// The Timeline tab's arithmetic (docs/vscode/understand/timeline.md), kept apart from the canvas so it is tested:
// which lanes show, time ↔ x, zoom and pan, the replay frame at a time, and the texts. As the plugin's TimelinePanel.
import type { CpuLaneData, TimelineCaptureInfo, TimelineEventView, TimelineFrameRef } from '../protocol/generated';

/** The lanes in the plugin's order; only those with events are drawn. */
export const LANES = ['input', 'route', 'app', 'log', 'network', 'state', 'js', 'performance', 'error'] as const;

/** The shortest stretch the lanes zoom to. */
export const MIN_SPAN_MS = 200;

export interface View {
  from: number;
  to: number;
}

/** The lanes that have events, in order, with the label the daemon gave them. */
export function shownLanes(events: TimelineEventView[]): { lane: string; label: string }[] {
  return LANES.flatMap((lane) => {
    const e = events.find((x) => x.lane === lane);
    return e ? [{ lane, label: e.laneLabel }] : [];
  });
}

export function xOf(view: View, width: number, t: number): number {
  return ((t - view.from) / Math.max(1, view.to - view.from)) * width;
}

export function timeAt(view: View, width: number, x: number): number {
  return view.from + (x / Math.max(1, width)) * (view.to - view.from);
}

/** Keeps [view] inside the capture and no shorter than [MIN_SPAN_MS] (the whole capture when it is shorter). */
export function clampView(view: View, start: number, end: number): View {
  const span = Math.min(end - start, Math.max(MIN_SPAN_MS, view.to - view.from));
  let from = Math.max(start, Math.min(view.from, end - span));
  if (!Number.isFinite(from)) from = start;
  return { from, to: from + span };
}

/** Zooms by [factor] (2 = twice closer) around [at], which stays where it is on screen. */
export function zoom(view: View, factor: number, at: number, start: number, end: number): View {
  const share = (at - view.from) / Math.max(1, view.to - view.from);
  const span = (view.to - view.from) / factor;
  return clampView({ from: at - share * span, to: at - share * span + span }, start, end);
}

/** Moves the view by [ms], within the capture. */
export function pan(view: View, ms: number, start: number, end: number): View {
  return clampView({ from: view.from + ms, to: view.to + ms }, start, end);
}

/** Shows [from]..[to] with a margin of a tenth on each side. */
export function zoomTo(from: number, to: number, start: number, end: number): View {
  const margin = Math.max(50, (to - from) / 10);
  return clampView({ from: from - margin, to: to + margin }, start, end);
}

/** The replay frame shown at [t]: the last one shown at or before it, else the first. */
export function frameAt(frames: TimelineFrameRef[], t: number): number | undefined {
  if (!frames.length) return undefined;
  let lo = 0;
  let hi = frames.length - 1;
  if (frames[0].t > t) return frames[0].index;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (frames[mid].t <= t) lo = mid;
    else hi = mid - 1;
  }
  return frames[lo].index;
}

/** The time from the capture's end: "−12.3s". */
export function ago(t: number, end: number): string {
  const s = (t - end) / 1000;
  return `${s < 0 ? '−' : '+'}${Math.abs(s).toFixed(1)}s`;
}

export function statusText(c: TimelineCaptureInfo): string {
  const seconds = Math.round((c.end - c.start) / 1000);
  const warnings = c.events.filter((e) => e.warning).length;
  const n = c.events.length;
  return `${seconds} s captured, ${n} event${n === 1 ? '' : 's'}${warnings ? ` (${warnings} warning${warnings === 1 ? '' : 's'})` : ''}, `
    + `${c.frames.length} frame${c.frames.length === 1 ? '' : 's'}. Drag along the lanes to scrub; double-click an event to open its code or request.`;
}

/** The event under x on [lane] (within [slop] px), the latest that starts before it. */
export function eventAt(events: TimelineEventView[], lane: string, view: View, width: number, x: number, slop = 4): TimelineEventView | undefined {
  let found: TimelineEventView | undefined;
  for (const e of events) {
    if (e.lane !== lane) continue;
    const left = xOf(view, width, e.time);
    const right = Math.max(left, xOf(view, width, e.end ?? e.time));
    if (x >= left - slop && x <= right + slop) found = e;
  }
  return found;
}

export interface SpanBox {
  x: number;
  width: number;
  depth: number;
  frame: number;
}

/** The profile's calls inside the view, as boxes; calls narrower than a pixel are left out. */
export function spanBoxes(cpu: CpuLaneData, view: View, width: number): SpanBox[] {
  const out: SpanBox[] = [];
  for (const s of cpu.spans) {
    const x0 = xOf(view, width, cpu.wallStart + s.startMs);
    const x1 = xOf(view, width, cpu.wallStart + s.endMs);
    if (x1 < 0 || x0 > width || x1 - x0 < 1) continue;
    out.push({ x: x0, width: x1 - x0, depth: s.depth, frame: s.frame });
  }
  return out;
}

/** What double-clicking an event does: zoom to a busy stretch, open its code, or show its request. */
export function openAction(e: TimelineEventView): { kind: 'zoom'; from: number; to: number } | { kind: 'code'; file: string; line: number; column: number } | { kind: 'request'; id: string } | undefined {
  if (e.lane === 'js' && e.end) return { kind: 'zoom', from: e.time, to: e.end };
  if (e.location) return { kind: 'code', file: e.location.file, line: e.location.line, column: e.location.column };
  if (e.requestId) return { kind: 'request', id: e.requestId };
  return undefined;
}

/** A label clipped to [maxChars], with an ellipsis. */
export function clip(text: string, maxChars: number): string {
  if (maxChars <= 0) return '';
  return text.length <= maxChars ? text : maxChars <= 1 ? '…' : `${text.slice(0, maxChars - 1)}…`;
}

/** Colours of the CPU spans by kind, light and dark, as the plugin's cpuColor. */
export const CPU_COLORS: Record<string, [string, string]> = {
  gc: ['#E6A23C', '#8A6420'],
  engine: ['#C8C8C8', '#5A5A5A'],
  ours: ['#F08C5A', '#A4502A'],
  'react-native': ['#7FB3E0', '#2F5F8A'],
  react: ['#9FD3E8', '#2E6E80'],
  library: ['#B9A7DA', '#5B4A80'],
  other: ['#F2C46D', '#8A6D2A'],
};
