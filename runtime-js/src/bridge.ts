/**
 * The channel between the injected runtime and the IDE.
 *
 * App → IDE: the IDE registers a CDP binding (`Runtime.addBinding("__dockside")`), which appears as a
 * global function; calling it with a string raises `Runtime.bindingCalled` in the IDE.
 * IDE → app: the IDE evaluates `__DOCKSIDE_RUNTIME__.call(name, args)` with `Runtime.evaluate`.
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
  callAsync(callId: number, name: string, args?: unknown): void;
  register(name: string, handler: Handler): void;
}

export function createRuntime(global: any): Runtime {
  const handlers = new Map<string, Handler>();
  const queue: string[] = [];

  function flush() {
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

  const runtime: Runtime = {
    version: 1,
    callAsync(callId, name, args) {
      const reply = (value: unknown, error?: string) => runtime.send("result", { callId, value, error });
      try {
        const result: any = runtime.call(name, args);
        if (result && typeof result.then === "function") {
          result.then(
            (value: unknown) => reply(value),
            (e: any) => reply(null, String(e?.message ?? e)),
          );
        } else {
          reply(result);
        }
      } catch (e: any) {
        reply(null, String(e?.message ?? e));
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
