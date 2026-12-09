import { PassThrough } from 'node:stream';
import { describe, expect, it } from 'vitest';
import { ErrorCodes, MessageParser, RpcConnection, RpcError, frame } from '../../src/rpc/connection';

/** A connection and the daemon's end of its pipes. */
function connect() {
  const toClient = new PassThrough();
  const fromClient = new PassThrough();
  const connection = new RpcConnection(toClient, fromClient);
  // Messages the connection sent, read in order by next() whether they came before or after the call.
  const unread: any[] = [];
  const waiters: ((m: any) => void)[] = [];
  new MessageParserFor(fromClient, (m) => {
    const waiter = waiters.shift();
    if (waiter) waiter(m);
    else unread.push(m);
  });
  const next = () => (unread.length ? Promise.resolve(unread.shift()) : new Promise<any>((resolve) => waiters.push(resolve)));
  const reply = (m: object) => toClient.write(frame(JSON.stringify({ jsonrpc: '2.0', ...m })));
  return { connection, next, reply, toClient };
}

class MessageParserFor {
  constructor(stream: PassThrough, onMessage: (m: any) => void) {
    const parser = new MessageParser((json) => onMessage(JSON.parse(json)));
    stream.on('data', (c: Buffer) => parser.push(c));
  }
}

describe('MessageParser', () => {
  it('splits messages that arrive in pieces, several at a time, with multi-byte characters', () => {
    const got: string[] = [];
    const parser = new MessageParser((json) => got.push(json));
    const bytes = Buffer.concat([frame('{"a":"é😀"}'), frame('{"b":2}')]);
    for (let i = 0; i < bytes.length; i += 3) parser.push(bytes.subarray(i, i + 3));
    expect(got).toEqual(['{"a":"é😀"}', '{"b":2}']);
  });

  it('refuses a message without a length', () => {
    const parser = new MessageParser(() => undefined);
    expect(() => parser.push(Buffer.from('Content-Type: x\r\n\r\n{}'))).toThrow(/Bad message header/);
  });
});

describe('RpcConnection', () => {
  it('answers requests in any order and turns errors into RpcError', async () => {
    const { connection, next, reply } = connect();
    const list = connection.request('device.list', {});
    const select = connection.request('device.select', { id: 'x' });
    const first = await next();
    const second = await next();
    expect(first).toMatchObject({ method: 'device.list', params: {} });
    reply({ id: second.id, error: { code: ErrorCodes.noDevice, message: 'No device' } });
    reply({ id: first.id, result: { devices: [], problems: ['adb missing'] } });
    await expect(list).resolves.toEqual({ devices: [], problems: ['adb missing'] });
    await expect(select).rejects.toMatchObject({ code: ErrorCodes.noDevice, message: 'No device' });
  });

  it('sends $/cancelRequest when the caller gives up', async () => {
    const { connection, next } = connect();
    let cancel!: () => void;
    const token = {
      isCancellationRequested: false,
      onCancellationRequested(l: () => void) {
        cancel = l;
        return { dispose() {} };
      },
    };
    void connection.request('log.get', {}, token).catch(() => undefined);
    const request = await next();
    cancel();
    expect(await next()).toEqual({ jsonrpc: '2.0', method: '$/cancelRequest', params: { id: request.id } });
  });

  it('answers the daemon’s requests, and refuses unknown ones', async () => {
    const { connection, next, reply } = connect();
    connection.onRequest('editor.secret', ({ key }) => ({ value: `secret of ${key}` }));
    connection.onRequest('editor.openLocation', () => {
      throw new RpcError(ErrorCodes.invalidParams, 'No such file');
    });
    reply({ id: 'd1', method: 'editor.secret', params: { key: 'figma' } });
    expect(await next()).toEqual({ jsonrpc: '2.0', id: 'd1', result: { value: 'secret of figma' } });
    reply({ id: 'd2', method: 'editor.openLocation', params: { path: '/x', line: 0 } });
    expect(await next()).toMatchObject({ id: 'd2', error: { code: ErrorCodes.invalidParams, message: 'No such file' } });
    reply({ id: 'd3', method: 'editor.previewCallCount', params: { path: '/x' } });
    expect(await next()).toMatchObject({ id: 'd3', error: { code: ErrorCodes.methodNotFound } });
  });

  it('delivers events to their listeners and to catch-all listeners', async () => {
    const { connection, reply } = connect();
    const named: unknown[] = [];
    const all: [string, unknown][] = [];
    connection.on('device/activity', (p) => named.push(p));
    connection.onAny((e, p) => all.push([e, p]));
    reply({ method: 'device/activity', params: { text: 'Booting' } });
    reply({ method: 'log/cleared', params: {} });
    await new Promise((r) => setTimeout(r, 10));
    expect(named).toEqual([{ text: 'Booting' }]);
    expect(all).toEqual([['device/activity', { text: 'Booting' }], ['log/cleared', {}]]);
  });

  it('fails waiting requests when the daemon goes away', async () => {
    const { connection, next, toClient } = connect();
    const closed = new Promise<void>((r) => connection.onClose(() => r()));
    const list = connection.request('device.list', {});
    await next();
    toClient.end();
    await closed;
    await expect(list).rejects.toThrow(/stopped/);
    await expect(connection.request('device.list', {})).rejects.toThrow(/not running/);
  });
});
