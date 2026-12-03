import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { Bridge, PROTOCOL, type Deps, type Tool } from "../src/bridge.js";
import { choose, NOT_RUNNING, readInstances, type Instance } from "../src/instances.js";

const instance = (over: Partial<Instance> = {}): Instance => ({
  pid: 1,
  port: 5000,
  token: "key",
  protocol: PROTOCOL,
  version: "0.2.0",
  ide: "WebStorm 2026.3",
  projects: [{ name: "app", path: "/work/app" }],
  ...over,
});

const shipped: Tool[] = [{ name: "rn_tap", description: "Taps.", inputSchema: { type: "object" } }];
const live: Tool[] = [...shipped, { name: "rn_new", description: "New.", inputSchema: { type: "object" } }];

function setup(over: Partial<Deps> & { running?: Instance[]; answer?: (body: any, init: any) => any } = {}) {
  let running = over.running ?? [instance()];
  let cached: Tool[] | null = null;
  const requests: { url: string; init: any; body: any }[] = [];
  const notified: object[] = [];
  const fetch = (async (url: string, init: any) => {
    const body = JSON.parse(init.body);
    requests.push({ url, init, body });
    const answer = over.answer?.(body, init);
    if (answer instanceof Error) throw answer;
    const result = answer ?? (body.method === "tools/list" ? { tools: live } : { content: [{ type: "text", text: `did ${body.params.name}` }], isError: false });
    return new Response(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }), { status: 200 });
  }) as typeof globalThis.fetch;
  const bridge = new Bridge({
    instances: () => running,
    wanted: "/work/app/src",
    fetch,
    notify: (m) => notified.push(m),
    snapshot: shipped,
    cache: { read: () => cached, write: (t) => (cached = t) },
    version: "0.2.0",
    ...over,
  });
  return {
    bridge,
    requests,
    notified,
    setRunning: (r: Instance[]) => (running = r),
    cached: () => cached,
    ask: async (method: string, params: object = {}) => (await bridge.handle({ jsonrpc: "2.0", id: 9, method, params })) as any,
  };
}

const textOf = (result: any) => result.content.map((c: any) => c.text).join("\n");

describe("the bridge", () => {
  it("initializes in the client's MCP version, or the newest", async () => {
    const { ask } = setup();
    expect((await ask("initialize", { protocolVersion: "2025-03-26" })).result.protocolVersion).toBe("2025-03-26");
    const newer = (await ask("initialize", { protocolVersion: "2099-01-01" })).result;
    expect(newer.protocolVersion).toBe("2025-06-18");
    expect(newer.capabilities.tools.listChanged).toBe(true);
    expect(newer.serverInfo.name).toBe("dockside");
  });

  it("answers no notification, and unknown methods with an error", async () => {
    const { bridge, ask } = setup();
    expect(await bridge.handle({ jsonrpc: "2.0", method: "notifications/initialized" })).toBeNull();
    expect((await ask("resources/list")).error.code).toBe(-32601);
    expect((await ask("ping")).result).toEqual({});
  });

  it("lists the plugin's tools and caches them", async () => {
    const { ask, requests, cached } = setup();
    const names = (await ask("tools/list")).result.tools.map((t: Tool) => t.name);
    expect(names).toEqual(["rn_tap", "rn_new", "dockside_status"]);
    expect(cached()).toEqual(live);
    expect(requests[0].url).toBe("http://127.0.0.1:5000/mcp");
    expect(requests[0].init.headers.Authorization).toBe("Bearer key");
  });

  it("lists the shipped tools while the IDE is closed, then the cached ones", async () => {
    const t = setup({ running: [] });
    expect((await t.ask("tools/list")).result.tools.map((x: Tool) => x.name)).toEqual(["rn_tap", "dockside_status"]);
    t.setRunning([instance()]);
    await t.ask("tools/list");
    t.setRunning([]);
    expect((await t.ask("tools/list")).result.tools.map((x: Tool) => x.name)).toEqual(["rn_tap", "rn_new", "dockside_status"]);
  });

  it("passes calls on to the plugin, for the agent's project", async () => {
    const { ask, requests } = setup();
    const result = (await ask("tools/call", { name: "rn_tap", arguments: { x: 0.5, y: 0.5 } })).result;
    expect(textOf(result)).toBe("did rn_tap");
    expect(requests[0].body.params).toEqual({ name: "rn_tap", arguments: { x: 0.5, y: 0.5 } });
    expect(requests[0].init.headers["X-Dockside-Project"]).toBe("/work/app");
  });

  it("says what to do when Dockside isn't running or stopped answering", async () => {
    const off = setup({ running: [] });
    const result = (await off.ask("tools/call", { name: "rn_tap", arguments: {} })).result;
    expect(result.isError).toBe(true);
    expect(textOf(result)).toBe(NOT_RUNNING);
    const gone = setup({ answer: () => new TypeError("fetch failed") });
    const lost = (await gone.ask("tools/call", { name: "rn_tap", arguments: {} })).result;
    expect(lost.isError).toBe(true);
    expect(textOf(lost)).toContain("Is WebStorm still open with /work/app?");
  });

  it("says which side to update when the versions don't match", async () => {
    const newer = setup({ running: [instance({ protocol: PROTOCOL + 1, version: "0.9.0" })] });
    expect(textOf((await newer.ask("tools/call", { name: "rn_tap" })).result)).toContain("@dockside/mcp@latest");
    expect(newer.requests).toHaveLength(0);
    const older = setup({ running: [instance({ protocol: PROTOCOL - 1, version: "0.0.1" })] });
    expect(textOf((await older.ask("tools/call", { name: "rn_tap" })).result)).toContain("Update the plugin in WebStorm");
  });

  it("reports its connection with dockside_status", async () => {
    const { ask, requests } = setup();
    const status = textOf((await ask("tools/call", { name: "dockside_status" })).result);
    expect(status).toContain("Connected to WebStorm 2026.3 (Dockside 0.2.0");
    expect(status).toContain("project /work/app");
    expect(requests).toHaveLength(0);
  });

  it("tells the client the tools changed when Dockside starts", async () => {
    const t = setup({ running: [] });
    await t.ask("tools/list");
    await t.bridge.poll();
    expect(t.notified).toHaveLength(0);
    t.setRunning([instance()]);
    await t.bridge.poll();
    expect(t.notified).toEqual([{ jsonrpc: "2.0", method: "notifications/tools/list_changed" }]);
    // Nothing new until it changes again.
    await t.bridge.poll();
    expect(t.notified).toHaveLength(1);
  });
});

describe("finding Dockside", () => {
  const dirs: string[] = [];
  afterEach(() => dirs.splice(0).forEach((d) => rmSync(d, { recursive: true, force: true })));

  it("reads the running instances and skips crashed, partial and foreign files", () => {
    const dir = mkdtempSync(join(tmpdir(), "dockside-"));
    dirs.push(dir);
    writeFileSync(join(dir, "10.json"), JSON.stringify(instance({ pid: 10 })));
    writeFileSync(join(dir, "11.json"), JSON.stringify(instance({ pid: 11 })));
    writeFileSync(join(dir, "12.json"), "{ half");
    writeFileSync(join(dir, ".13.json.tmp"), JSON.stringify(instance({ pid: 13 })));
    writeFileSync(join(dir, "14.json"), JSON.stringify({ hello: 1 }));
    const found = readInstances(dir, (pid) => pid !== 11);
    expect(found.map((i) => i.pid)).toEqual([10]);
    expect(readInstances(join(dir, "missing"))).toEqual([]);
  });

  it("picks the innermost open project the agent works in", () => {
    const a = instance({ pid: 1, projects: [{ name: "app", path: "/work/app" }, { name: "nested", path: "/work/app/packages/ui" }] });
    const b = instance({ pid: 2, projects: [{ name: "other", path: "/work/other" }] });
    const pick = (wanted: string) => {
      const c = choose([a, b], wanted);
      return "error" in c ? c.error : `${c.instance.pid}:${c.project.name}`;
    };
    expect(pick("/work/app")).toBe("1:app");
    expect(pick("/work/app/src")).toBe("1:app");
    expect(pick("/work/app/packages/ui/src")).toBe("1:nested");
    expect(pick("/work/other")).toBe("2:other");
    // Started above one project: that one.
    expect(choose([b], "/work").hasOwnProperty("project")).toBe(true);
    // Started elsewhere with several open: says how to choose.
    expect(pick("/")).toContain("DOCKSIDE_PROJECT");
    // Only one project open: that one, wherever the agent is (Claude Desktop starts in /).
    expect("project" in choose([b], "/")).toBe(true);
    expect(choose([], "/work/app")).toEqual({ error: NOT_RUNNING });
  });
});
