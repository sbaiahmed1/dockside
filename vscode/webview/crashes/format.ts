// Pure helpers of the Crashes tab (unit tested).
import type { CrashFrame, CrashSummary } from '../../src/protocol/generated';

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** "9 Dec 11:48:04" in the local time zone, as the plugin shows it; the ISO text itself when it does not parse. */
export function crashTime(iso: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getDate()} ${MONTHS[d.getMonth()]} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** How a frame is shown: a link into the project, the app's own code, or someone else's (greyed). */
export function frameKind(frame: CrashFrame): 'link' | 'ours' | 'other' {
  if (frame.file) return 'link';
  return frame.ours ? 'ours' : 'other';
}

/** The crash to show once the list changes: the one shown before if it is still there, else the newest. */
export function keepSelection(crashes: CrashSummary[], selected: string | undefined): string | undefined {
  if (selected && crashes.some((c) => c.id === selected)) return selected;
  return crashes[0]?.id;
}
