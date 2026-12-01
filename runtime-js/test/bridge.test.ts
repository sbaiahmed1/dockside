import { describe, expect, it } from "vitest";
import { BINDING, createRuntime } from "../src/bridge";

describe("bridge", () => {
  it("queues messages until the binding exists, then flushes in order", () => {
    const global: any = {};
    const runtime = createRuntime(global);
    runtime.send("a", 1);
    runtime.send("b", { x: 2 });
    const received: string[] = [];
    global[BINDING] = (m: string) => received.push(m);
    runtime.send("c");
    expect(received.map((m) => JSON.parse(m).type)).toEqual(["a", "b", "c"]);
    expect(JSON.parse(received[1]).payload).toEqual({ x: 2 });
  });

  it("dispatches calls to registered handlers", () => {
    const runtime = createRuntime({});
    runtime.register("double", (n: number) => n * 2);
    expect(runtime.call("double", 21)).toBe(42);
    expect(() => runtime.call("missing")).toThrow(/no handler/);
  });

  it("answers promises through result messages, synchronous calls at once", async () => {
    const global: any = {};
    const received: any[] = [];
    global[BINDING] = (m: string) => received.push(JSON.parse(m));
    const runtime = createRuntime(global);
    runtime.register("later", (n: number) => Promise.resolve(n + 1));
    runtime.register("boom", () => {
      throw new Error("bad");
    });
    runtime.register("now", (n: number) => n * 2);
    expect(runtime.callAsync(7, "later", 1)).toBeUndefined();
    expect(runtime.callAsync(8, "boom")).toEqual({ sync: true, value: null, error: "bad" });
    expect(runtime.callAsync(9, "now", 4)).toEqual({ sync: true, value: 8 });
    await Promise.resolve();
    await Promise.resolve();
    const results = received.filter((m) => m.type === "result").map((m) => m.payload);
    expect(results).toEqual([{ callId: 7, value: 2 }]);
  });

  it("survives unserializable payloads", () => {
    const global: any = {};
    const received: string[] = [];
    global[BINDING] = (m: string) => received.push(m);
    const runtime = createRuntime(global);
    const cyclic: any = {};
    cyclic.self = cyclic;
    runtime.send("cyclic", cyclic);
    expect(JSON.parse(received[0]).type).toBe("cyclic");
  });

  it("goes over the direct socket once it is open, answering calls over it", async () => {
    const sockets: any[] = [];
    class FakeSocket {
      readyState = 0;
      sent: string[] = [];
      onopen?: () => void;
      onmessage?: (e: { data: string }) => void;
      constructor(public url: string) {
        sockets.push(this);
      }
      send(m: string) {
        this.sent.push(m);
      }
      close() {
        this.readyState = 3;
      }
    }
    const viaBinding: string[] = [];
    const global: any = { WebSocket: FakeSocket, [BINDING]: (m: string) => viaBinding.push(m) };
    const runtime = createRuntime(global);
    runtime.register("double", (n: number) => n * 2);
    runtime.register("later", (n: number) => Promise.resolve(n + 1));
    expect(runtime.connect("ws://127.0.0.1:1/?key=k")).toBe(true);
    runtime.send("before");
    const types = () => viaBinding.map((m) => JSON.parse(m).type).filter((t) => t !== "socketEvent");
    expect(types()).toEqual(["before"]);
    const ws = sockets[0];
    ws.readyState = 1;
    ws.onopen!();
    expect(runtime.connected()).toBe(true);
    runtime.send("after", 1);
    ws.onmessage!({ data: JSON.stringify({ id: 3, name: "double", args: 21 }) });
    ws.onmessage!({ data: JSON.stringify({ id: 4, name: "later", args: 1 }) });
    await Promise.resolve();
    await Promise.resolve();
    const sent = ws.sent.map((m: string) => JSON.parse(m));
    expect(sent[0]).toEqual({ type: "after", payload: 1 });
    expect(sent.filter((m: any) => m.type === "result").map((m: any) => m.payload)).toEqual([
      { callId: 3, value: 42 },
      { callId: 4, value: 2 },
    ]);
    expect(types()).toEqual(["before"]);
    expect(viaBinding.map((m) => JSON.parse(m).payload?.event).filter(Boolean)).toEqual(["open"]);
  });

  it("opens its socket with the app's own WebSocket, never the network capture's wrapper", () => {
    const made: string[] = [];
    class Original {
      readyState = 0;
      constructor(public url: string) {
        made.push("original");
      }
      send() {}
      close() {}
    }
    const global: any = { WebSocket: function Wrapper() { made.push("wrapper"); }, __DOCKSIDE_NETWORK_ORIGINALS__: { WebSocket: Original } };
    createRuntime(global).connect("ws://127.0.0.1:1/?key=k");
    expect(made).toEqual(["original"]);
  });
});
