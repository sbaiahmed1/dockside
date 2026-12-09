import { describe, expect, it } from 'vitest';
import type { TimelineCaptureInfo, TimelineEventView } from '../../src/protocol/generated';
import { ago, clampView, clip, eventAt, frameAt, openAction, pan, shownLanes, spanBoxes, statusText, timeAt, xOf, zoom, zoomTo } from '../../src/timeline/lanes';

const ev = (time: number, lane: string, extra: Partial<TimelineEventView> = {}): TimelineEventView => ({ time, lane, laneLabel: lane.toUpperCase(), title: `${lane}@${time}`, warning: false, ...extra });

describe('timeline lanes', () => {
  it('shows only lanes with events, in the plugin order', () => {
    expect(shownLanes([ev(1, 'error'), ev(2, 'input'), ev(3, 'network')]).map((l) => l.lane)).toEqual(['input', 'network', 'error']);
  });

  it('maps time to x and back', () => {
    const v = { from: 1000, to: 2000 };
    expect(xOf(v, 500, 1500)).toBe(250);
    expect(timeAt(v, 500, 250)).toBe(1500);
  });

  it('zooms around a point that stays put, and never past the capture or below 200 ms', () => {
    const z = zoom({ from: 0, to: 10_000 }, 2, 2500, 0, 10_000);
    expect(z).toEqual({ from: 1250, to: 6250 });
    expect(zoom({ from: 0, to: 300 }, 10, 100, 0, 10_000).to - zoom({ from: 0, to: 300 }, 10, 100, 0, 10_000).from).toBe(200);
    expect(zoom({ from: 0, to: 10_000 }, 0.1, 5000, 0, 10_000)).toEqual({ from: 0, to: 10_000 });
  });

  it('pans within the capture and zooms to a stretch with a margin', () => {
    expect(pan({ from: 0, to: 1000 }, -500, 0, 10_000)).toEqual({ from: 0, to: 1000 });
    expect(pan({ from: 0, to: 1000 }, 9500, 0, 10_000)).toEqual({ from: 9000, to: 10_000 });
    expect(zoomTo(4000, 5000, 0, 10_000)).toEqual({ from: 3900, to: 5100 });
    expect(clampView({ from: 5, to: 6 }, 0, 100)).toEqual({ from: 0, to: 100 });
  });

  it('finds the frame shown at a time', () => {
    const frames = [{ index: 0, t: 100 }, { index: 1, t: 200 }, { index: 2, t: 300 }];
    expect(frameAt(frames, 50)).toBe(0);
    expect(frameAt(frames, 250)).toBe(1);
    expect(frameAt(frames, 999)).toBe(2);
    expect(frameAt([], 5)).toBeUndefined();
  });

  it('finds the event under the pointer, requests by their whole length', () => {
    const v = { from: 0, to: 1000 };
    const events = [ev(100, 'log'), ev(500, 'network', { end: 800 }), ev(600, 'log')];
    expect(eventAt(events, 'network', v, 1000, 700)?.time).toBe(500);
    expect(eventAt(events, 'log', v, 1000, 103)?.time).toBe(100);
    expect(eventAt(events, 'log', v, 1000, 300)).toBeUndefined();
  });

  it('opens a busy stretch by zooming, else the code, else the request', () => {
    expect(openAction(ev(10, 'js', { end: 90, location: { file: '/a.ts', line: 3, column: 1 } }))).toEqual({ kind: 'zoom', from: 10, to: 90 });
    expect(openAction(ev(10, 'error', { location: { file: '/a.ts', line: 3, column: 1 } }))).toEqual({ kind: 'code', file: '/a.ts', line: 3, column: 1 });
    expect(openAction(ev(10, 'network', { requestId: '7' }))).toEqual({ kind: 'request', id: '7' });
    expect(openAction(ev(10, 'input'))).toBeUndefined();
  });

  it('keeps CPU spans wider than a pixel inside the view', () => {
    const cpu = { wallStart: 1000, frames: [], spans: [{ depth: 0, startMs: 0, endMs: 500, frame: 0 }, { depth: 1, startMs: 10, endMs: 10.5, frame: 1 }, { depth: 0, startMs: 5000, endMs: 6000, frame: 0 }] };
    expect(spanBoxes(cpu, { from: 1000, to: 2000 }, 100)).toEqual([{ x: 0, width: 50, depth: 0, frame: 0 }]);
  });

  it('writes the status, the time before the end and clipped labels', () => {
    const c = { captureId: '1', capturedAt: 0, start: 0, end: 30_000, app: 'Shop', device: 'iPhone', frames: [{ index: 0, t: 0 }], events: [ev(1, 'log'), ev(2, 'error', { warning: true })] } as TimelineCaptureInfo;
    expect(statusText(c)).toBe('30 s captured, 2 events (1 warning), 1 frame. Drag along the lanes to scrub; double-click an event to open its code or request.');
    expect(ago(17_700, 30_000)).toBe('−12.3s');
    expect(clip('Profile screen', 5)).toBe('Prof…');
    expect(clip('ok', 5)).toBe('ok');
  });
});
