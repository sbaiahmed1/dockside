// The Recording notifications' texts, as the plugin's RecordingActions.report() words them.

/** The notification for a saved file. */
export function savedText(kind: 'screenshot' | 'recording' | 'replay', copied = false): string {
  if (kind === 'screenshot') return copied ? 'Screenshot saved and copied' : 'Screenshot saved';
  return kind === 'recording' ? 'Recording saved' : 'Replay saved (last 30 seconds)';
}
