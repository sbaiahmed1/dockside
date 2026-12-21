// The rows of the Network view's Initiator tab (the plugin's NetworkPanel.InitiatorView).
import type { InitiatorFrame } from '../../src/protocol/generated';

export interface InitiatorRow {
  name: string;
  /** The end of the path and the line: `src/api/users.ts:42`. */
  place: string;
  /** The whole location, for the tooltip. */
  title: string;
  /** The project's own code: a link that opens it. */
  link: boolean;
  frame: InitiatorFrame;
}

export function initiatorRows(frames: InitiatorFrame[]): InitiatorRow[] {
  return frames.map((f) => ({
    name: f.functionName || '<anonymous>',
    place: `${f.file.split('/').slice(-3).join('/')}:${f.line}`,
    title: `${f.file}:${f.line}:${f.column}`,
    link: f.inProject,
    frame: f,
  }));
}

export function noInitiator(isWebSocket: boolean): string {
  return isWebSocket ? 'WebSocket connections show no initiator.' : 'No call stack for this request.';
}
