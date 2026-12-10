// Ship → Health (docs/vscode/ship/expo-health-upgrade.md): the lines the plugin's HealthPanel shows, for the webview.
import type { HealthDoctor, HealthTarget, HealthTargets, HealthUpgrade, HealthVersions } from '../protocol/generated';

export const DOCTOR_ABOUT = "Expo's own checks of the project: package versions for the SDK, app config, native modules. Runs npx expo-doctor (downloaded the first time).";
export const UPGRADE_ABOUT = 'Every newer version, each at its newest patch. The next one is picked: Expo recommends going one SDK at a time. Nothing changes until you apply.';

/** "Expo SDK 58.0.26 · React Native 0.88.1". */
export function versionsLine(v?: HealthVersions): string {
  const parts = [v?.expo && `Expo SDK ${v.expo}`, v?.reactNative && `React Native ${v.reactNative}`].filter(Boolean);
  return parts.length ? parts.join('  ·  ') : 'No React Native app found in this project.';
}

export function doctorLine(d: HealthDoctor): string {
  switch (d.state) {
    case 'running': return 'Running…';
    case 'notExpo': return 'This is not an Expo project.';
    case 'done': return d.summary ?? (d.passed ? 'No issues found' : 'Issues found');
    default: return '';
  }
}

/** "SDK 58", "React Native 0.83". */
export function targetName(t: HealthTarget, expo: boolean): string {
  return expo ? `SDK ${t.series}` : `React Native ${t.series}`;
}

/** The grey part of a target row: "58.0.26 · React Native 0.88.1". */
export function targetDetail(t: HealthTarget): string {
  return [t.version, t.reactNative && `React Native ${t.reactNative}`].filter(Boolean).join('  ·  ');
}

export function targetsLine(t: HealthTargets): string {
  switch (t.state) {
    case 'loading': return 'Looking for newer versions…';
    case 'failed': return t.message ?? 'The versions could not be read.';
    case 'loaded': {
      const what = t.expo ? 'Expo SDK' : 'React Native';
      return t.targets?.length ? `${t.targets.length} newer than ${what} ${t.current}:` : `${what} ${t.current} is the newest release.`;
    }
    default: return '';
  }
}

/** The target picked at first: the recommended one. */
export function recommendedOf(t: HealthTargets): string | undefined {
  return t.targets?.find((x) => x.recommended)?.version;
}

export function planTitle(u: HealthUpgrade): string {
  const n = u.plan?.changes.length ?? 0;
  return `Upgrading to ${u.plan?.target}: ${n} change${n === 1 ? '' : 's'} in package.json`;
}

export function planNote(u: HealthUpgrade): string {
  return `Then npm install${u.expo ? ' and npx expo install --fix' : ''} run here; the next Run rebuilds the app.`
    + (u.plan?.nativeDiffUrl ? ' The ios and android folders are kept by hand: apply React Native’s template changes to them too.' : '');
}

export function upgradeLine(u: HealthUpgrade): string {
  switch (u.state) {
    case 'planning': return `Working out the changes for ${u.target}…`;
    case 'failed': return u.message ?? 'The upgrade failed.';
    case 'installing': return `Installing ${u.target}…`;
    case 'installed': return u.ok
      ? `Upgraded to ${u.target}. The next Run rebuilds the app (native code changed).`
      : 'The install failed: see its output below. package.json is already changed (Undo in the editor puts it back).';
    default: return '';
  }
}

/** Planning or installing: the Upgrade buttons wait. */
export function upgradeBusy(u: HealthUpgrade): boolean {
  return u.state === 'planning' || u.state === 'installing';
}

/** Appends a `health/installOutput` chunk to what is shown, capped like the daemon's. */
export function withOutput(shown: string, chunk: { text: string; reset?: boolean }, max = 200_000): string {
  return (chunk.reset ? chunk.text : shown + chunk.text).slice(-max);
}
