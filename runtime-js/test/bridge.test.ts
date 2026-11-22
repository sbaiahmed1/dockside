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

  it("reports async results and errors through result messages", async () => {
    const global: any = {};
    const received: any[] = [];
    global[BINDING] = (m: string) => received.push(JSON.parse(m));
    const runtime = createRuntime(global);
    runtime.register("later", (n: number) => Promise.resolve(n + 1));
    runtime.register("boom", () => {
      throw new Error("bad");
    });
    runtime.callAsync(7, "later", 1);
    runtime.callAsync(8, "boom");
    await Promise.resolve();
    await Promise.resolve();
    const results = received.filter((m) => m.type === "result").map((m) => m.payload);
    expect(results).toContainEqual({ callId: 7, value: 2 });
    expect(results).toContainEqual({ callId: 8, value: null, error: "bad" });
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
});
