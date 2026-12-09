// The Accessibility tab's texts, as the plugin's AccessibilityPanel.show: kept apart from the view for the unit tests.
import type { A11yIssueItem, A11yResult } from '../../src/protocol/generated';

export type Severity = 'error' | 'warning' | 'info';
export const SEVERITIES: { severity: Severity; icon: string; label: string }[] = [
  { severity: 'error', icon: 'error', label: 'Show Errors' },
  { severity: 'warning', icon: 'warning', label: 'Show Warnings' },
  { severity: 'info', icon: 'info', label: 'Show Suggestions' },
];

export function counts(issues: A11yIssueItem[]): Record<Severity, number> {
  const out: Record<Severity, number> = { error: 0, warning: 0, info: 0 };
  for (const i of issues) out[i.severity as Severity]++;
  return out;
}

export function shownIssues(result: A11yResult | undefined, hidden: readonly string[]): A11yIssueItem[] {
  return (result?.issues ?? []).filter((i) => !hidden.includes(i.severity));
}

/** "2026-12-09T10:31:12Z" as "2026-12-09 10:31". */
function savedAt(at: string): string {
  return at.slice(0, 16).replace('T', ' ');
}

/** The line above the tables. */
export function summary(result: A11yResult | undefined): string {
  if (!result) return '';
  const c = counts(result.issues);
  const since = result.comparison
    ? ` Since the baseline (${savedAt(result.comparison.savedAt)}): ${result.comparison.new} new, ${result.comparison.fixed} fixed, ${result.comparison.open} still open.`
    : '';
  const screens = result.screens ?? [];
  if (screens.length) {
    const audited = screens.filter((s) => s.audited).length;
    const skipped = screens.filter((s) => !s.audited);
    return `${audited} of ${screens.length} screens audited: ${c.error} errors, ${c.warning} warnings, ${c.info} suggestions.${since}`
      + (skipped.length ? ` Not audited: ${skipped.map((s) => `${s.screen} (${s.note ?? 'skipped'})`).join(', ')}` : '');
  }
  const standard = `${result.screenReader} focus modelled (${result.focus.length} stops). Checked against EN 301 549 (V3.2.1, WCAG 2.1 AA; V4.1.1 target size).`;
  return result.issues.length === 0
    ? `No issues found in ${result.checked} elements on screen.${since} ${standard}`
    : `${result.checked} elements checked: ${c.error} errors, ${c.warning} warnings, ${c.info} suggestions.${since} ${standard} Double-click an issue to open its code.`;
}

export function readerTitle(result: A11yResult | undefined): string {
  return result ? `${result.screenReader} (${result.focus.length} stops)` : 'Screen reader';
}

export function nativeTitle(result: A11yResult | undefined): string {
  if (!result) return 'Native tree';
  if (!result.native) return 'Native tree (unavailable)';
  const exposed = result.native.filter((r) => r.status !== 'Expected, not exposed').length;
  return `Native tree (${exposed}, ${result.nativeOnly ?? 0} native only)`;
}

/** The Component column: the screen it was found on (Audit Every Screen), the component and the element. */
export function where(issue: A11yIssueItem): string {
  return `${issue.screen ? `${issue.screen}  ›  ` : ''}${issue.component}  ·  ${issue.element}`;
}
