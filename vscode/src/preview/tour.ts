// The Screen Tour's texts (docs/vscode/ship/screen-tour.md), without vscode, so they can be tested.
import type { PreviewComparisons, TourPlan } from '../protocol/generated';

/** The question before a tour: what it visits, what it leaves out, what it does to the device. */
export function tourQuestion(plan: TourPlan, action: 'save' | 'compare'): string {
  const routes = plan.routes.length;
  const left = plan.skipped.length ? `; left out (they take parameters): ${plan.skipped.join(', ')}` : '';
  const what = action === 'save' ? 'and keeps the pictures as the new baseline' : 'and compares each screen with the baseline';
  return `The Screen Tour visits ${routes} route${routes === 1 ? '' : 's'} in light and dark mode ${what}${left}. ` +
    'Animations are turned off and the app is reloaded; the device is put back afterwards.';
}

/** The message after a tour (the daemon's status line, or why it stopped). */
export function tourMessage(result: PreviewComparisons): string {
  if (result.stopped) return "Stopped. The device's settings were put back.";
  return result.note ?? `${result.results.filter((r) => r.changed).length} of ${result.results.length} screens changed`;
}
