// Network rules without the vscode API, so unit tests can load them.
import type { NetworkLab } from '../protocol/generated';

/** What the status bar warns about ("Slow 3G · 10% loss · 2 rules"), or undefined when the traffic is left alone. */
export function labSummary(lab: NetworkLab): string | undefined {
  const parts = [
    lab.profile !== 'none' ? lab.profileLabel : undefined,
    lab.loss > 0 ? `${lab.loss}% loss` : undefined,
    lab.rules.length ? `${lab.rules.length} ${lab.rules.length === 1 ? 'rule' : 'rules'}` : undefined,
  ].filter(Boolean);
  return parts.length ? parts.join(' · ') : undefined;
}
