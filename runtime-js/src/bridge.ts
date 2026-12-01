/**
 * The channel between the injected runtime and the IDE.
 *
 * App → IDE: the IDE registers a CDP binding (`Runtime.addBinding("__dockside")`), which appears as a
 * global function; calling it with a string raises `Runtime.bindingCalled` in the IDE.
 * IDE → app: the IDE evaluates `__DOCKSIDE_RUNTIME__.call(name, args)` with `Runtime.evaluate`.
 *
 * Faster, when the IDE offers it: a WebSocket the runtime opens to the IDE (`connect(url)`). Both
 * ways go over it then: calls as `{ id, name, args }`, answers and messages as `{ type, payload }`.
 * A CDP evaluation or binding call costs tens of milliseconds on a phone; a socket message a few.
 */

export const BINDING = "__dockside";
export const GLOBAL = "__DOCKSIDE_RUNTIME__";

export type Handler = (args: any) => unknown;

export interface Runtime {
  version: number;
  /** Bundle build id; an injected runtime replaces an installed one with a different build. */
  build?: string;
  send(type: string, payload?: unknown): void;
  call(name: string, args?: unknown): unknown;
  /**
   * Runs a handler and reports its (possibly asynchronous) result as a `result` message carrying
   * `callId`. Used instead of CDP's awaitPromise, which does not work with React Native's Promise
   * polyfill.
   */
  /**
   * Runs a handler whose answer may be a promise. A synchronous answer is returned at once, as
   * `{ sync: true, value }` (or `error`), in the evaluation's own result; a promise's comes later
   * as a `result` message. Messages are much slower to arrive than the evaluation's result.
   */
  callAsync(callId: number, name: string, args?: unknown): unknown;
  register(name: string, handler: Handler): void;
  /** Opens the direct socket to the IDE (replacing an earlier one). */
  connect(url: string): boolean;
  /** Whether the direct socket is open. */
  connected(): boolean;
}

export function createRuntime(global: any): Runtime {
  const handlers = new Map<string, Handler>();
  const queue: string[] = [];
  let socket: any = null;

  function flush() {
    if (socket && socket.readyState === 1) {
      while (queue.length > 0) {
        try {
          socket.send(queue.shift()!);
        } catch {
          socket = null;
          break;
        }
      }
      if (queue.length === 0) return true;
    }
    const binding = global[BINDING];
    if (typeof binding !== "function") return false;
    while (queue.length > 0) {
      try {
        binding(queue.shift()!);
      } catch {
        // The IDE went away; messages are best effort.
      }
    }
    return true;
  }

  /** A call that came over the socket: answered over it, at once or when its promise settles. */
  function onSocketCall(data: string) {
    let message: any;
    try {
      message = JSON.parse(data);
    } catch {
      return;
    }
    if (typeof message?.id !== "number" || typeof message.name !== "string") return;
    const reply = (value: unknown, error?: string) => runtime.send("result", { callId: message.id, value: value === undefined ? null : value, error });
    try {
      const result: any = runtime.call(message.name, message.args);
      if (result && typeof result.then === "function") {
        result.then(
          (value: unknown) => reply(value),
          (e: any) => reply(null, String(e?.message ?? e)),
        );
      } else reply(result);
    } catch (e: any) {
      reply(null, String(e?.message ?? e));
    }
  }

  const runtime: Runtime = {
    version: 1,
    connect(url) {
      // The app's own WebSocket, not the network capture's wrapper: that one reports every frame
      // with send(), which would go over this very socket and report itself again, without end.
      const WebSocketClass = global.__DOCKSIDE_NETWORK_ORIGINALS__?.WebSocket ?? global.WebSocket;
      if (typeof WebSocketClass !== "function") return false;
      try {
        socket?.close?.();
      } catch {
        // already closed
      }
      // Socket events go over the binding: the IDE sees why a socket did not work.
      const tell = (event: string, detail?: unknown) => {
        const binding = global[BINDING];
        if (typeof binding === "function") {
          try {
            binding(JSON.stringify({ type: "socketEvent", payload: { event, url, detail } }));
          } catch {
            // the IDE went away
          }
        }
      };
      let ws: any;
      try {
        ws = new WebSocketClass(url);
      } catch (e: any) {
        tell("failed", String(e?.message ?? e));
        return false;
      }
      socket = ws;
      ws.onopen = () => {
        tell("open");
        if (socket === ws) flush();
      };
      ws.onmessage = (e: any) => {
        if (typeof e?.data === "string") onSocketCall(e.data);
        else tell("message", typeof e?.data);
      };
      const drop = (event: string) => (e: any) => {
        tell(event, e?.message ?? e?.reason ?? e?.code);
        if (socket === ws) socket = null;
      };
      ws.onclose = drop("close");
      ws.onerror = drop("error");
      return true;
    },
    connected() {
      return !!socket && socket.readyState === 1;
    },
    callAsync(callId, name, args) {
      const reply = (value: unknown, error?: string) => runtime.send("result", { callId, value, error });
      try {
        const result: any = runtime.call(name, args);
        if (result && typeof result.then === "function") {
          result.then(
            (value: unknown) => reply(value),
            (e: any) => reply(null, String(e?.message ?? e)),
          );
          return undefined;
        }
        return { sync: true, value: result === undefined ? null : result };
      } catch (e: any) {
        return { sync: true, value: null, error: String(e?.message ?? e) };
      }
    },
    send(type, payload) {
      let message: string;
      try {
        message = JSON.stringify({ type, payload });
      } catch {
        message = JSON.stringify({ type, payload: String(payload) });
      }
      queue.push(message);
      if (queue.length > 500) queue.splice(0, queue.length - 500);
      flush();
    },
    call(name, args) {
      const handler = handlers.get(name);
      if (!handler) throw new Error(`Dockside runtime has no handler "${name}"`);
      return handler(args);
    },
    register(name, handler) {
      handlers.set(name, handler);
    },
  };
  return runtime;
}
