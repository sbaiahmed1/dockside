import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const fake = vi.hoisted(() => ({ settings: {} as Record<string, unknown>, spawn: vi.fn() }));
vi.mock('vscode', () => ({
  version: '1.106.0',
  EventEmitter: class { event = () => ({ dispose() {} }); fire() {} dispose() {} },
  Uri: { joinPath: () => ({ fsPath: '/data' }) },
  workspace: { getConfiguration: () => { const now = { ...fake.settings }; return { get: (key: string, other: unknown) => now[key] ?? other }; } },
}));
vi.mock('node:child_process', () => ({ spawn: fake.spawn }));
vi.mock('node:fs', () => ({ mkdirSync: () => undefined }));
vi.mock('../../src/daemon/launch', () => ({ prepareBundle() {}, resolveLaunch: () => ({ command: 'daemon', args: [], env: {} }), HEALTHY_AFTER_MS: 1, RESTART_DELAYS_MS: [] }));

import { DaemonClient } from '../../src/daemon/DaemonClient';

/** Starts a daemon that runs [duringHello] before it answers; the requests it got. */
async function started(duringHello: () => void): Promise<{ method: string; params: { settings: Record<string, unknown> } }[]> {
  const got: { method: string; params: { settings: Record<string, unknown> } }[] = [];
  const child = Object.assign(new EventEmitter(), { stdin: new PassThrough(), stdout: new PassThrough(), stderr: new PassThrough(), pid: 1, kill() {} });
  fake.spawn.mockReturnValue(child);
  child.stdin.on('data', (data: Buffer) => {
    for (const body of data.toString().split(/Content-Length: \d+\r\n\r\n/).filter((t) => t.startsWith('{'))) {
      const m = JSON.parse(body);
      got.push(m);
      if (m.method === 'daemon.hello') duringHello();
      const answer = JSON.stringify({ jsonrpc: '2.0', id: m.id, result: { daemonVersion: '1', capabilities: [] } });
      child.stdout.write(`Content-Length: ${Buffer.byteLength(answer)}\r\n\r\n${answer}`);
    }
  });
  const context = { globalStorageUri: {}, logUri: { fsPath: '/log' }, extensionPath: '/ext', workspaceState: { get: () => undefined } };
  const client = new DaemonClient(context as never, { uri: { fsPath: '/app' } } as never, { append() {}, appendLine() {} } as never, () => ({ dispose() {} }));
  await client.start();
  expect(client.state.kind).toBe('running');
  return got;
}

describe('the settings of a daemon that starts', () => {
  beforeEach(() => { fake.settings = {}; });

  it('are sent once when they stay the same', async () => {
    expect((await started(() => undefined)).map((m) => m.method)).toEqual(['daemon.hello']);
  });

  it('are sent again when one changed meanwhile', async () => {
    const got = await started(() => { fake.settings['recording.showTouches'] = false; });
    expect(got.map((m) => [m.method, m.params.settings.showTouchesInRecordings])).toEqual([['daemon.hello', true], ['settings.update', false]]);
  });
});
