// JSON-RPC 2.0 with Content-Length framing, the daemon's control channel (docs/vscode/foundations/daemon-protocol.md).
// The same rules as the daemon's RpcConnection: numeric ids for our requests, `$/cancelRequest` to cancel, and
// requests from the daemon (`editor.*`) answered by registered handlers.
import type { Readable, Writable } from 'node:stream';
import type { Events, Requests, ReverseRequests } from '../protocol/generated';

export const ErrorCodes = {
  parseError: -32700,
  invalidRequest: -32600,
  methodNotFound: -32601,
  invalidParams: -32602,
  internalError: -32603,
  noDevice: -32001,
  appNotConnected: -32002,
  notAvailable: -32003,
  timedOut: -32004,
  protocolMismatch: -32010,
  cancelled: -32800,
} as const;

export class RpcError extends Error {
  constructor(readonly code: number, message: string, readonly data?: unknown) {
    super(message);
    this.name = 'RpcError';
  }
}

/** Stops waiting for a request; the daemon is told with `$/cancelRequest`. */
export interface Cancellation {
  readonly isCancellationRequested: boolean;
  onCancellationRequested(listener: () => void): { dispose(): void };
}

type Id = number | string;
type Message = {
  jsonrpc?: string;
  id?: Id | null;
  method?: string;
  params?: unknown;
  result?: unknown;
  error?: { code: number; message: string; data?: unknown };
};
type ReverseHandler = (params: unknown, cancelled: AbortSignal) => unknown | Promise<unknown>;

const MAX_MESSAGE = 64 * 1024 * 1024;

/** Splits a byte stream into messages: `Content-Length: n\r\n…\r\n\r\n` then n bytes of UTF-8 JSON. */
export class MessageParser {
  private buffer: Buffer = Buffer.alloc(0);

  constructor(private readonly onMessage: (json: string) => void) {}

  push(chunk: Buffer): void {
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk;
    for (;;) {
      const end = this.buffer.indexOf('\r\n\r\n');
      if (end < 0) return;
      const headers = this.buffer.subarray(0, end).toString('ascii').split('\r\n');
      const lengthHeader = headers.find((h) => h.toLowerCase().startsWith('content-length:'));
      const length = lengthHeader ? Number(lengthHeader.slice('content-length:'.length).trim()) : NaN;
      if (!Number.isInteger(length) || length < 0 || length > MAX_MESSAGE) {
        throw new Error(`Bad message header: ${headers.join(' | ')}`);
      }
      const start = end + 4;
      if (this.buffer.length < start + length) return;
      const body = this.buffer.subarray(start, start + length).toString('utf8');
      this.buffer = this.buffer.subarray(start + length);
      this.onMessage(body);
    }
  }
}

export function frame(json: string): Buffer {
  const body = Buffer.from(json, 'utf8');
  return Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`, 'ascii'), body]);
}

export class RpcConnection {
  private nextId = 1;
  private readonly pending = new Map<Id, { resolve(v: unknown): void; reject(e: Error): void }>();
  private readonly handlers = new Map<string, ReverseHandler>();
  private readonly running = new Map<Id, AbortController>();
  private readonly listeners = new Map<string, Set<(payload: unknown) => void>>();
  private readonly closeListeners = new Set<(error?: Error) => void>();
  private closed = false;

  constructor(input: Readable, private readonly output: Writable) {
    const parser = new MessageParser((json) => this.receive(json));
    input.on('data', (chunk: Buffer) => {
      try {
        parser.push(chunk);
      } catch (e) {
        this.close(e as Error);
      }
    });
    input.on('end', () => this.close());
    input.on('close', () => this.close());
    input.on('error', (e) => this.close(e));
    output.on('error', (e) => this.close(e));
  }

  get isClosed(): boolean {
    return this.closed;
  }

  request<M extends keyof Requests>(method: M, params: Requests[M]['params'], token?: Cancellation): Promise<Requests[M]['result']> {
    return this.requestRaw(method, params, token) as Promise<Requests[M]['result']>;
  }

  /** For names the generated maps do not know yet, such as requests forwarded from a webview. */
  requestRaw(method: string, params: unknown, token?: Cancellation): Promise<unknown> {
    if (this.closed) return Promise.reject(new RpcError(ErrorCodes.internalError, 'The daemon is not running.'));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      if (token) {
        if (token.isCancellationRequested) {
          this.pending.delete(id);
          reject(new RpcError(ErrorCodes.cancelled, 'Cancelled'));
          return;
        }
        const sub = token.onCancellationRequested(() => {
          if (this.pending.has(id)) this.notifyRaw('$/cancelRequest', { id });
        });
        const settle = () => sub.dispose();
        const entry = this.pending.get(id)!;
        this.pending.set(id, {
          resolve: (v) => (settle(), entry.resolve(v)),
          reject: (e) => (settle(), entry.reject(e)),
        });
      }
      this.send({ jsonrpc: '2.0', id, method, params: params ?? {} });
    });
  }

  onRequest<M extends keyof ReverseRequests>(
    method: M,
    handler: (params: ReverseRequests[M]['params'], cancelled: AbortSignal) => ReverseRequests[M]['result'] | Promise<ReverseRequests[M]['result']>,
  ): { dispose(): void } {
    this.handlers.set(method, handler as ReverseHandler);
    return { dispose: () => this.handlers.delete(method) };
  }

  on<E extends keyof Events>(event: E, listener: (payload: Events[E]) => void): { dispose(): void } {
    return this.onRaw(event, listener as (payload: unknown) => void);
  }

  onRaw(event: string, listener: (payload: unknown) => void): { dispose(): void } {
    let set = this.listeners.get(event);
    if (!set) this.listeners.set(event, (set = new Set()));
    set.add(listener);
    return { dispose: () => set!.delete(listener) };
  }

  /** Every notification, for forwarding to webviews. */
  onAny(listener: (event: string, payload: unknown) => void): { dispose(): void } {
    return this.onRaw('*', listener as unknown as (payload: unknown) => void);
  }

  onClose(listener: (error?: Error) => void): { dispose(): void } {
    this.closeListeners.add(listener);
    return { dispose: () => this.closeListeners.delete(listener) };
  }

  notifyRaw(method: string, params: unknown): void {
    this.send({ jsonrpc: '2.0', method, params });
  }

  close(error?: Error): void {
    if (this.closed) return;
    this.closed = true;
    const reason = new RpcError(ErrorCodes.internalError, error ? `The daemon connection failed: ${error.message}` : 'The daemon stopped.');
    for (const p of this.pending.values()) p.reject(reason);
    this.pending.clear();
    for (const c of this.running.values()) c.abort();
    this.running.clear();
    for (const l of this.closeListeners) l(error);
  }

  private send(message: Message): void {
    if (this.closed) return;
    this.output.write(frame(JSON.stringify(message)));
  }

  private receive(json: string): void {
    let message: Message;
    try {
      message = JSON.parse(json);
    } catch {
      this.send({ jsonrpc: '2.0', id: null, error: { code: ErrorCodes.parseError, message: 'Parse error' } });
      return;
    }
    if (message.method !== undefined) {
      if (message.id !== undefined && message.id !== null) void this.answer(message.id, message.method, message.params);
      else this.notified(message.method, message.params);
      return;
    }
    if (message.id === undefined || message.id === null) return;
    const waiting = this.pending.get(message.id);
    if (!waiting) return;
    this.pending.delete(message.id);
    if (message.error) waiting.reject(new RpcError(message.error.code, message.error.message, message.error.data));
    else waiting.resolve(message.result);
  }

  private notified(method: string, params: unknown): void {
    if (method === '$/cancelRequest') {
      const id = (params as { id?: Id } | undefined)?.id;
      if (id !== undefined) this.running.get(id)?.abort();
      return;
    }
    for (const l of this.listeners.get(method) ?? []) safely(() => l(params));
    for (const l of this.listeners.get('*') ?? []) safely(() => (l as unknown as (e: string, p: unknown) => void)(method, params));
  }

  private async answer(id: Id, method: string, params: unknown): Promise<void> {
    const handler = this.handlers.get(method);
    if (!handler) {
      this.send({ jsonrpc: '2.0', id, error: { code: ErrorCodes.methodNotFound, message: `Unknown method ${method}` } });
      return;
    }
    const controller = new AbortController();
    this.running.set(id, controller);
    try {
      const result = await handler(params ?? {}, controller.signal);
      if (controller.signal.aborted) this.send({ jsonrpc: '2.0', id, error: { code: ErrorCodes.cancelled, message: 'Cancelled' } });
      else this.send({ jsonrpc: '2.0', id, result: result ?? {} });
    } catch (e) {
      const error = e instanceof RpcError ? e : new RpcError(ErrorCodes.internalError, e instanceof Error ? e.message : String(e));
      this.send({ jsonrpc: '2.0', id, error: { code: error.code, message: error.message, data: error.data } });
    } finally {
      this.running.delete(id);
    }
  }
}

function safely(f: () => void): void {
  try {
    f();
  } catch (e) {
    console.error('[dockside] event listener failed', e);
  }
}
