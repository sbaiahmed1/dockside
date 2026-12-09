// The Animations tab's speeds and texts, shared by the commands and the tab's page (no DOM, no vscode: unit tested).
// The same wording as the plugin's AnimationsPanel.
import type { AnimationClock, TouchAreaItem } from '../protocol/generated';

export const SPEEDS = [1, 0.5, 0.25, 0.1];

/** A size in points as the plugin writes it: whole when close to whole, else one decimal. */
export function points(v: number): string {
  return Math.abs(v - Math.round(v)) < 0.05 ? String(Math.round(v)) : v.toFixed(1);
}

export function speedLabel(speed: number): string {
  switch (speed) {
    case 1: return '1×';
    case 0.5: return '½×';
    case 0.25: return '¼×';
    case 0.1: return '⅒×';
    default: return `${points(speed)}×`;
  }
}

/** The status line under the clock's buttons. */
export function clockText(clock: AnimationClock | undefined): string {
  if (!clock) return 'Animations run at normal speed.';
  if (clock.error) return clock.error;
  if (clock.paused) return `Paused at ${speedLabel(clock.speed)}. Next Frame moves the animations on.`;
  if (clock.speed !== 1) return `Animations run at ${speedLabel(clock.speed)}.`;
  return 'Animations run at normal speed.';
}

/** Whether the touch area is grown by hitSlop. */
export function grown(a: TouchAreaItem): boolean {
  const f = a.frame;
  const h = a.hit;
  return f.x !== h.x || f.y !== h.y || f.width !== h.width || f.height !== h.height;
}

/** Smaller than the platform's minimum target (44 points on iOS, 48 dp on Android). */
export function small(a: TouchAreaItem, minimum: number): boolean {
  return a.hitWidth < minimum || a.hitHeight < minimum;
}

/** The list row's details after the kind: the name, the size, the grown size, disabled. */
export function areaDetails(a: TouchAreaItem): string[] {
  const parts: string[] = [];
  if (a.name && a.name !== a.kind) parts.push(a.name);
  parts.push(`${points(a.width)} × ${points(a.height)}`);
  if (grown(a)) parts.push(`touch area ${points(a.hitWidth)} × ${points(a.hitHeight)}`);
  if (!a.enabled) parts.push('disabled');
  return parts;
}

/** The label drawn on the device in the area, as OverlayPainters.paintTouchAreas. */
export function areaLabel(a: TouchAreaItem, minimum: number): string {
  return a.kind + (a.enabled ? '' : ' (off)') + (small(a, minimum) ? `  ${points(a.hitWidth)}×${points(a.hitHeight)}` : '');
}
