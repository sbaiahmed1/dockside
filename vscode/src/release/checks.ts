// The Release tab's list of findings (docs/vscode/ship/store-checks.md), as the plugin's ChecksView builds its tree:
// findings grouped by area, areas worst first then by name, the ones with something to fix open.
import type { ReleaseFinding } from '../protocol/generated';

export type Severity = ReleaseFinding['severity'];

/** Posted to the tab by the extension: a run started, or ended (with why it could not run). */
export type ReleaseRunState = { kind: 'store'; running: boolean; error?: string };

export const SEVERITY_ORDER: Severity[] = ['error', 'warning', 'info', 'ok'];
export const SEVERITY_LABEL: Record<Severity, string> = { error: 'Error', warning: 'Warning', info: 'Note', ok: 'Passed' };
export const SEVERITY_ICON: Record<Severity, string> = { error: 'error', warning: 'warning', info: 'info', ok: 'pass' };
export const PLATFORM_LABEL: Record<ReleaseFinding['platform'], string> = { ios: 'iOS', android: 'Android', both: 'iOS and Android' };

export type Area = {
  name: string;
  findings: ReleaseFinding[];
  /** The worst severity in the area, for its icon. */
  worst: Severity;
  /** "2 to fix", or "5 passed" when nothing is an error or a warning. */
  count: string;
  /** Whether it starts open: it has an error or a warning. */
  open: boolean;
};

const rank = (s: Severity) => SEVERITY_ORDER.indexOf(s);

export function areasOf(findings: ReleaseFinding[], showPassed: boolean): Area[] {
  const byArea = new Map<string, ReleaseFinding[]>();
  for (const f of findings) {
    if (!showPassed && f.severity === 'ok') continue;
    const list = byArea.get(f.area) ?? [];
    list.push(f);
    byArea.set(f.area, list);
  }
  return [...byArea].map(([name, list]) => {
    const worst = list.reduce<Severity>((w, f) => (rank(f.severity) < rank(w) ? f.severity : w), 'ok');
    const problems = list.filter((f) => f.severity === 'error' || f.severity === 'warning').length;
    return { name, findings: list, worst, count: problems === 0 ? `${list.length} passed` : `${problems} to fix`, open: problems > 0 };
  }).sort((a, b) => rank(a.worst) - rank(b.worst) || (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
}

/** "AndroidManifest.xml:12", the file's name and its line when known. */
export function whereOf(f: ReleaseFinding): string | undefined {
  if (!f.file) return undefined;
  const name = f.file.split(/[\\/]/).pop() ?? f.file;
  return (f.line ?? 0) > 0 ? `${name}:${f.line}` : name;
}

/** Image findings open in the image preview rather than as text. */
export function isImage(file: string): boolean {
  return /\.(png|jpe?g|gif|webp|bmp|ico|svg)$/i.test(file);
}
