// Pure helpers of the device settings commands (docs/vscode/run-debug/device-settings.md), kept apart for unit tests.

export type BiometricAction = 'enroll' | 'unenroll' | 'match' | 'fail';

export const BIOMETRIC_ACTIONS: { id: BiometricAction; label: string }[] = [
  { id: 'enroll', label: 'Enroll' },
  { id: 'unenroll', label: 'Unenroll' },
  { id: 'match', label: 'Matching scan' },
  { id: 'fail', label: 'Failing scan' },
];

/** `48.85, 2.35` or `48.85 2.35`: a latitude and a longitude in range, or undefined. */
export function parseCoordinates(text: string): { latitude: number; longitude: number } | undefined {
  const parts = text.trim().split(/[\s,;]+/).filter(Boolean);
  if (parts.length !== 2) return undefined;
  const [latitude, longitude] = parts.map(Number);
  if (!Number.isFinite(latitude) || !Number.isFinite(longitude)) return undefined;
  if (Math.abs(latitude) > 90 || Math.abs(longitude) > 180) return undefined;
  return { latitude, longitude };
}

/** A BCP 47 tag the simulator and emulator take (`fr-FR`, `pt_BR`, `zh-Hant-TW`). */
export function isLocale(text: string): boolean {
  return /^[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*$/.test(text.trim());
}

/** A URL with a scheme (`https://…`, `expoapp://explore`). */
export function isUrl(text: string): boolean {
  return /^[A-Za-z][A-Za-z0-9+.-]*:\/\/\S*$/.test(text.trim());
}
