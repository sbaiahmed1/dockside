import { describe, expect, it } from 'vitest';
import type { BoxModel } from '../../src/protocol/generated';
import { boxTooltip, contentSize, focusShapes, points, ringPath, sideText, sidesText, valueText } from '../../webview/style/boxModel';

const box: BoxModel = {
  id: 1, name: 'Card', element: 'View',
  frame: { x: 0.1, y: 0.2, width: 0.5, height: 0.25 },
  width: 200, height: 100,
  margin: { top: 8, right: 8, bottom: 8, left: 8 },
  border: { top: 1, right: 1, bottom: 1, left: 1 },
  padding: { top: 10, right: 20, bottom: 10, left: 20 },
  flex: { direction: 'row', justify: 'flex-start', align: 'stretch', wrap: 'nowrap', mainGap: 8 },
  children: [{ x: 0.4, y: 0.25, width: 0.1, height: 0.1 }, { x: 0.15, y: 0.25, width: 0.1, height: 0.1 }],
  rootWidth: 400, rootHeight: 400,
};

describe('box model text', () => {
  it('formats points and sides as the plugin does', () => {
    expect(points(12)).toBe('12');
    expect(points(12.02)).toBe('12');
    expect(points(12.34)).toBe('12.3');
    expect(sideText(undefined)).toBe('auto');
    expect(sideText(0)).toBe('–');
    expect(sideText(4.5)).toBe('4.5');
    expect(sidesText(box.margin)).toBe('8');
    expect(sidesText(box.padding)).toBe('10 20');
    expect(sidesText({ top: 1, right: 2, bottom: 3 })).toBe('1 2 3 auto');
    expect(contentSize(box)).toBe('158 × 78');
    expect(boxTooltip(box)).toBe('margin 8\nborder 1\npadding 10 20\nrow, justify flex-start, align stretch, gap 8');
    expect(valueText('red')).toBe('red');
    expect(valueText(4)).toBe('4');
    expect(valueText([{ rotate: '4deg' }])).toBe('[{"rotate":"4deg"}]');
  });
});

describe('the Layout overlay focus', () => {
  it('grows the frame by the margin and shrinks it by border and padding, in fractions of the root view', () => {
    const s = focusShapes(box);
    expect(s.margin.x).toBeCloseTo(0.1 - 8 / 400);
    expect(s.margin.width).toBeCloseTo(0.5 + 16 / 400);
    expect(s.inBorder.y).toBeCloseTo(0.2 + 1 / 400);
    expect(s.content.x).toBeCloseTo(0.1 + 21 / 400);
    expect(s.content.height).toBeCloseTo(0.25 - 22 / 400);
    expect(s.label).toBe('Card › View  200 × 100  ·  row, gap 8');
  });

  it('marks the gaps between children along the main axis, in order', () => {
    const [gap] = focusShapes(box).gaps;
    expect(gap.x).toBeCloseTo(0.25);
    expect(gap.width).toBeCloseTo(0.15);
    expect(focusShapes({ ...box, flex: undefined }).gaps).toEqual([]);
  });

  it('draws a ring as two subpaths, and nothing for an empty outer box', () => {
    const outer = { x: 0, y: 0, width: 1, height: 1 };
    const inner = { x: 0.25, y: 0.25, width: 0.5, height: 0.5 };
    expect(ringPath(outer, inner, { width: 100, height: 100 })).toBe('M0 0h100v100h-100ZM25 25h50v50h-50Z');
    expect(ringPath({ ...outer, width: 0 }, inner, { width: 100, height: 100 })).toBe('');
  });
});
