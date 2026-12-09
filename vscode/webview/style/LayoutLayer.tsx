// The Layout overlay over the device screen: a thin outline of every view and, for the focus (the element under the
// pointer in Inspect, else the one chosen in Styles), its margin, border, padding, content and flex gaps in the colours
// of browsers' developer tools (the plugin's OverlayPainters.paintLayout).
import type { LayoutOverlay } from '../../src/protocol/generated';
import type { Box } from '../device/inspect';
import { focusShapes, ringPath } from './boxModel';

export function LayoutLayer({ overlay, screen }: { overlay: LayoutOverlay; screen: Box }) {
  const size = { width: screen.width, height: screen.height };
  const px = (r: { x: number; y: number; width: number; height: number }) =>
    ({ x: r.x * size.width, y: r.y * size.height, width: Math.max(1, r.width * size.width), height: Math.max(1, r.height * size.height) });
  const focus = overlay.focus ? focusShapes(overlay.focus) : undefined;
  const frame = focus && px(focus.frame);
  // The label sits above the frame, or below it at the top of the screen.
  const labelY = frame ? (frame.y >= 16 ? frame.y - 4 : Math.min(size.height - 4, frame.y + frame.height + 12)) : 0;
  return (
    <svg className="layout-overlay" style={{ left: screen.left, top: screen.top, width: screen.width, height: screen.height }}
      viewBox={`0 0 ${size.width} ${size.height}`} aria-hidden="true">
      {overlay.boxes?.map((b) => {
        const r = px(b.rect);
        return <rect key={b.id} className="layout-box" x={r.x + 0.5} y={r.y + 0.5} width={r.width - 1} height={r.height - 1} />;
      })}
      {focus && frame && (
        <g>
          <path className="layout-margin" fillRule="evenodd" d={ringPath(focus.margin, focus.frame, size)} />
          <path className="layout-border" fillRule="evenodd" d={ringPath(focus.frame, focus.inBorder, size)} />
          <path className="layout-padding" fillRule="evenodd" d={ringPath(focus.inBorder, focus.content, size)} />
          {focus.gaps.map((g, i) => <rect key={i} className="layout-gap" {...px(g)} />)}
          {focus.content.width > 0 && focus.content.height > 0 && <rect className="layout-content" {...px(focus.content)} />}
          <rect className="layout-frame" x={frame.x} y={frame.y} width={frame.width} height={frame.height} />
          <text className="layout-label" x={Math.max(2, Math.min(frame.x + 2, size.width - focus.label.length * 6))} y={labelY}>{focus.label}</text>
        </g>
      )}
    </svg>
  );
}
