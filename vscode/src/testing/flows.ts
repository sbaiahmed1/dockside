// Texts and rules for Maestro flows (docs/vscode/run-debug/mirror-and-test-recording.md), apart from VS Code so the
// unit tests can check them.
import * as path from 'node:path';

/** A Maestro flow Dockside lists: a .yaml / .yml file in a `.maestro` folder. */
export function isFlowPath(file: string): boolean {
  return /\.ya?ml$/i.test(file) && path.basename(path.dirname(file)) === '.maestro';
}

/** What a run ended with, for the notification. */
export function runResultText(name: string, r: { passed: boolean; log: string[]; error?: string | null }): string {
  if (r.error) return `${name} did not run: ${r.error}`;
  if (r.passed) return `${name} passed (${r.log.length} ${r.log.length === 1 ? 'step' : 'steps'})`;
  return `${name} failed: ${r.log[r.log.length - 1] ?? 'no step passed.'}`;
}

/** The status bar text while recording. */
export function recordingText(steps: number): string {
  return `$(circle-filled) Test · ${steps} ${steps === 1 ? 'step' : 'steps'}`;
}
