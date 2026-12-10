// The webview's side of the message bus: typed requests to the daemon (through the extension) and events.
import type { Events, Requests } from '../src/protocol/generated';
import type { ToExtension, ToWebview, ViewConfig } from '../src/webview-messages';

interface VsCodeApi {
  postMessage(message: ToExtension): void;
  getState<T>(): T | undefined;
  setState<T>(state: T): void;
}
declare function acquireVsCodeApi(): VsCodeApi;

export const vscode = acquireVsCodeApi();

export const config: ViewConfig = JSON.parse(document.getElementById('dockside-config')!.textContent!);

export class RequestError extends Error {
  constructor(readonly code: number, message: string) {
    super(message);
  }
}

let nextId = 1;
const pending = new Map<number, { resolve(v: unknown): void; reject(e: Error): void }>();
const listeners = new Map<string, Set<(payload: unknown) => void>>();

window.addEventListener('message', (e: MessageEvent<ToWebview>) => {
  const m = e.data;
  if (m?.type === 'response') {
    const p = pending.get(m.id);
    if (!p) return;
    pending.delete(m.id);
    if (m.error) p.reject(new RequestError(m.error.code, m.error.message));
    else p.resolve(m.result);
  } else if (m?.type === 'event') {
    for (const l of listeners.get(m.event) ?? []) l(m.payload);
  }
});

export function request<M extends keyof Requests>(method: M, params: Requests[M]['params']): Promise<Requests[M]['result']> {
  return requestRaw(method, params) as Promise<Requests[M]['result']>;
}

/** Also for the extension's own `view.*` requests. */
export function requestRaw(method: string, params: unknown): Promise<unknown> {
  const id = nextId++;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve: resolve as (v: unknown) => void, reject });
    vscode.postMessage({ type: 'request', id, method, params });
  });
}

/** Listens to a daemon event; the extension forwards it while some listener wants it. */
export function on<E extends keyof Events>(event: E, listener: (payload: Events[E]) => void): () => void {
  return onRaw(event, listener as (payload: unknown) => void);
}

/** Also for the extension's own `view/*` events. */
export function onRaw(event: string, listener: (payload: unknown) => void): () => void {
  let set = listeners.get(event);
  if (!set) listeners.set(event, (set = new Set()));
  const first = set.size === 0;
  set.add(listener);
  if (first && !event.startsWith('view/')) vscode.postMessage({ type: 'subscribe', events: [event] });
  return () => {
    set!.delete(listener);
    if (set!.size === 0 && !event.startsWith('view/')) vscode.postMessage({ type: 'unsubscribe', events: [event] });
  };
}

export function command(command: string, ...args: unknown[]): void {
  vscode.postMessage({ type: 'command', command, args });
}

/** The page's saved state (the split, the group and tab chosen): VS Code keeps it with the panel. */
export interface PageState {
  /** The divider: the device's share of the width side by side, of the height when the tools are below. */
  split?: number;
  splitDown?: number;
  group?: string;
  tabs?: Record<string, string>;
  /** The Logs tab's level and timestamps. */
  /** The Components tab's Show Host Views. */
  componentsHost?: boolean;
  logs?: { min: import('../src/protocol/generated').LogLevel; timestamps: boolean };
  /** The Accessibility tab's severities turned off. */
  a11yHidden?: string[];
  /** The Release tab's inner tab, and Store Checks' Show Passed Checks. */
  releaseTab?: string;
  releaseShowPassed?: boolean;
  /** The device view's colour vision. */
  vision?: string;
}

export function pageState(): PageState {
  return vscode.getState<PageState>() ?? {};
}

export function savePageState(change: Partial<PageState>): void {
  vscode.setState({ ...pageState(), ...change });
}

/** Messages the extension sent while the page loaded come once it says it is ready. */
export function announceReady(): void {
  vscode.postMessage({ type: 'ready' });
}
