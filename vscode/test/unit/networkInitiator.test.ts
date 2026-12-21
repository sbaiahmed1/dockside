// The Network view's Initiator tab (the plugin's NetworkInitiatorPanelTest).
import { describe, expect, it } from 'vitest';
import type { InitiatorFrame } from '../../src/protocol/generated';
import { initiatorRows, noInitiator } from '../../webview/network/initiatorRows';

const frames: InitiatorFrame[] = [
  { functionName: 'fetchJson', file: '/work/app/node_modules/ky/index.js', line: 10, column: 2, inProject: false },
  { functionName: '', file: '/work/app/src/api/users.ts', line: 42, column: 10, inProject: true },
];

describe('the Initiator tab', () => {
  it('shows each frame short, with the whole location as its tooltip; only the project frames are links', () => {
    expect(initiatorRows(frames).map(({ name, place, title, link }) => ({ name, place, title, link }))).toEqual([
      { name: 'fetchJson', place: 'node_modules/ky/index.js:10', title: '/work/app/node_modules/ky/index.js:10:2', link: false },
      { name: '<anonymous>', place: 'src/api/users.ts:42', title: '/work/app/src/api/users.ts:42:10', link: true },
    ]);
    expect(initiatorRows(frames)[1].frame).toBe(frames[1]);
  });

  it('says why there is no stack', () => {
    expect(noInitiator(false)).toBe('No call stack for this request.');
    expect(noInitiator(true)).toBe('WebSocket connections show no initiator.');
  });
});
