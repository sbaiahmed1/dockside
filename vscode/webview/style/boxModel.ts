// The pure parts of the box model diagram and the Layout overlay: point formatting as the plugin's `points()` and
// `Edges.toString()`, and the overlay's shapes in fractions of the app's root view (OverlayPainters).
import type { BoxModel, Rect, Sides } from '../../src/protocol/generated';

/** A style value as the table shows it and its editor starts from: text as it is, the rest as JSON. */
export function valueText(v: unknown): string {
  return typeof v === 'string' ? v : JSON.stringify(v);
}

/** A length in points: whole numbers without decimals, others with one. */
export function points(v: number): string {
  return Math.abs(v - Math.round(v)) < 0.05 ? String(Math.round(v)) : v.toFixed(1);
}

/** One side in the diagram: `auto` when unset, `–` for zero. */
export function sideText(v: number | null | undefined): string {
  if (v === undefined || v === null) return 'auto';
  return v === 0 ? '–' : points(v);
}

/** Four sides as CSS shorthand: `8`, `8 16`, or all four. */
export function sidesText(s: Sides): string {
  const f = (v?: number | null) => (v === undefined || v === null ? 'auto' : points(v));
  const all = [s.top, s.right, s.bottom, s.left].map((v) => v ?? null);
  if (all.every((v) => v === all[0])) return f(all[0]);
  if (all[0] === all[2] && all[1] === all[3]) return `${f(all[0])} ${f(all[3])}`;
  return all.map(f).join(' ');
}

const h = (s: Sides) => (s.left ?? 0) + (s.right ?? 0);
const v = (s: Sides) => (s.top ?? 0) + (s.bottom ?? 0);

/** The content's size, in points: the frame less the border and padding. */
export function contentSize(m: BoxModel): string {
  return `${points(m.width - h(m.border) - h(m.padding))} × ${points(m.height - v(m.border) - v(m.padding))}`;
}

/** The tooltip: every layer and the flex layout. */
export function boxTooltip(m: BoxModel): string {
  const flex = m.flex ? `\n${m.flex.direction}, justify ${m.flex.justify}, align ${m.flex.align}${m.flex.mainGap !== undefined && m.flex.mainGap !== null ? `, gap ${points(m.flex.mainGap)}` : ''}` : '';
  return `margin ${sidesText(m.margin)}\nborder ${sidesText(m.border)}\npadding ${sidesText(m.padding)}${flex}`;
}

/** [r] grown by sides in points ([sign] -1 shrinks it), in fractions of the root view. */
function grow(r: Rect, s: Sides, m: BoxModel, sign = 1): Rect {
  const sx = 1 / m.rootWidth;
  const sy = 1 / m.rootHeight;
  return {
    x: r.x - sign * (s.left ?? 0) * sx,
    y: r.y - sign * (s.top ?? 0) * sy,
    width: r.width + sign * h(s) * sx,
    height: r.height + sign * v(s) * sy,
  };
}

export interface FocusShapes {
  margin: Rect;
  frame: Rect;
  inBorder: Rect;
  content: Rect;
  /** The gaps between children along the main axis. */
  gaps: Rect[];
  /** `Card › View  320 × 80  ·  row, gap 8` */
  label: string;
}

/** The focus's layers, from the margin's outer edge to the content, as OverlayPainters.paintBoxModel draws them. */
export function focusShapes(m: BoxModel): FocusShapes {
  const frame = m.frame;
  const inBorder = grow(frame, m.border, m, -1);
  const gaps: Rect[] = [];
  if (m.flex) {
    const row = m.flex.direction.startsWith('row');
    const kids = [...(m.children ?? [])].sort((a, b) => (row ? a.x - b.x : a.y - b.y));
    for (let i = 0; i + 1 < kids.length; i++) {
      const a = kids[i];
      const b = kids[i + 1];
      if (row) {
        const x1 = a.x + a.width;
        if (b.x - x1 > 0) gaps.push({ x: x1, y: Math.min(a.y, b.y), width: b.x - x1, height: Math.max(a.y + a.height, b.y + b.height) - Math.min(a.y, b.y) });
      } else {
        const y1 = a.y + a.height;
        if (b.y - y1 > 0) gaps.push({ x: Math.min(a.x, b.x), y: y1, width: Math.max(a.x + a.width, b.x + b.width) - Math.min(a.x, b.x), height: b.y - y1 });
      }
    }
  }
  let label = m.name || m.element;
  if (m.element && m.element !== m.name) label += ` › ${m.element}`;
  label += `  ${points(m.width)} × ${points(m.height)}`;
  if (m.flex) label += `  ·  ${m.flex.direction}${m.flex.mainGap !== undefined && m.flex.mainGap !== null ? `, gap ${points(m.flex.mainGap)}` : ''}`;
  return { margin: grow(frame, m.margin, m), frame, inBorder, content: grow(inBorder, m.padding, m, -1), gaps, label };
}

/** An SVG path for the ring between [outer] and [inner] (filled with `evenodd`), in the units of [scale]. */
export function ringPath(outer: Rect, inner: Rect, scale: { width: number; height: number }): string {
  if (outer.width <= 0 || outer.height <= 0) return '';
  const r = (q: Rect) => {
    const x = q.x * scale.width;
    const y = q.y * scale.height;
    return `M${x} ${y}h${q.width * scale.width}v${q.height * scale.height}h${-q.width * scale.width}Z`;
  };
  return inner.width > 0 && inner.height > 0 ? r(outer) + r(inner) : r(outer);
}
