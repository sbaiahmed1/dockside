// One tab asks another to show something: the Timeline shows a request in Network. The wish is kept until the
// target tab (mounted only once opened) takes it.
import { command } from './bus';

let pendingRequest: string | undefined;
const listeners = new Set<(id: string) => void>();

export function revealRequest(id: string): void {
  pendingRequest = id;
  listeners.forEach((l) => l(id));
  command('dockside.showTool', 'Network');
}

/** Calls [listener] with a request to show, now if one is waiting. */
export function onRevealRequest(listener: (id: string) => void): () => void {
  listeners.add(listener);
  if (pendingRequest !== undefined) listener(pendingRequest);
  return () => listeners.delete(listener);
}

export function takeRevealedRequest(id: string): void {
  if (pendingRequest === id) pendingRequest = undefined;
}
