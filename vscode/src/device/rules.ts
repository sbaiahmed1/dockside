// Device rules without the vscode API, so unit tests can load them.
import type { Device } from '../protocol/generated';

/** As the plugin's chooser: another running device, or one of the other platform (booted when chosen). */
export function mirrorCandidates(devices: Device[], selected: Device | undefined): Device[] {
  return devices.filter((d) => d.id !== selected?.id && (d.running || d.platform !== selected?.platform));
}
