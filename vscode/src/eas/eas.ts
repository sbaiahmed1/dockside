// Ship → EAS (docs/vscode/ship/eas.md): what the plugin's EasPanel shows, for the webview and the commands.
import type { EasBuild, EasUpdate } from '../protocol/generated';

/** The tab's state, kept by the extension and posted as `view/eas`. */
export type EasState = {
  /** What runs now ("Reading from EAS…"); the status line shows it with a spinner. */
  busy?: string;
  /** The status line: the outcome of the last action, or the counts after a refresh. */
  status: string;
  /** The account a refresh found; null when not logged in or not read yet. */
  account: string | null;
  /** The last refresh found no account: the tab offers to log in. */
  notLoggedIn: boolean;
  builds: EasBuild[];
  updates: EasUpdate[];
};

export const NOT_LOGGED_IN = 'Not logged in to Expo: run `npx eas-cli login` in a terminal, then refresh.';
export const PLATFORMS = ['ios', 'android', 'all'] as const;
/** Offered when the app has no eas.json, as the plugin does. */
export const DEFAULT_PROFILES = ['development', 'preview', 'production'];

export function initialState(): EasState {
  return { status: 'Refresh to read the project’s builds and updates (needs an Expo account).', account: null, notLoggedIn: false, builds: [], updates: [] };
}

/** "2026-12-01 10:00" from an ISO date; empty without one. */
export function shortDate(iso?: string | null): string {
  return iso ? iso.slice(0, 16).replace('T', ' ') : '';
}

/** "ios development · finished · 1.0.0 · 2026-12-01 10:00", the plugin's build row. */
export function buildLine(b: EasBuild): string {
  return [`${b.platform}${b.profile ? ` ${b.profile}` : ''}`, b.status, b.appVersion, shortDate(b.createdAt)].filter(Boolean).join(' · ');
}

/** "preview · Fix the header · android, ios · runtime 1.0.0 · 2026-12-01 10:00", the plugin's update row. */
export function updateLine(u: EasUpdate): string {
  return [u.branch, u.message, u.platform, u.runtimeVersion ? `runtime ${u.runtimeVersion}` : undefined, shortDate(u.createdAt)].filter(Boolean).join(' · ');
}

/** The status line after a refresh. */
export function summaryOf(account: string, builds: number, updates: number): string {
  return `Logged in as ${account} · ${builds} build${builds === 1 ? '' : 's'} · ${updates} update${updates === 1 ? '' : 's'}`;
}

/** "Started: ios 1a2b3c4d, android 5e6f7a8b", as the plugin says it. */
export function startedLine(builds: EasBuild[]): string {
  return `Started: ${builds.map((b) => `${b.platform} ${b.id.slice(0, 8)}`).join(', ')}`;
}

export function publishedLine(count: number, branch: string): string {
  return `Published ${count} update${count === 1 ? '' : 's'} to ${branch}.`;
}

/** The profiles to offer: eas.json's, or the usual three. */
export function profileChoices(profiles: string[]): string[] {
  return profiles.length ? profiles : DEFAULT_PROFILES;
}
