import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { Bridge, PROTOCOL, type Deps, type Tool } from "../src/bridge.js";
import { choose, editorName, NOT_RUNNING, readInstances, type Instance } from "../src/instances.js";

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
  it("tells the agent the instructions shipped with the tools", async () => {
    expect((await setup({ instructions: "Use rn_tap." }).ask("initialize", {})).result.instructions).toBe("Use rn_tap.");
    expect((await setup().ask("initialize", {})).result.instructions).toContain("Dockside");
  });

  it("the tools.json it ships has instructions, hints and every tool", async () => {
    const file = JSON.parse(readFileSync(new URL("../tools.json", import.meta.url), "utf8"));
    expect(file.instructions).toContain("rn_screenshot");
    const tap = file.tools.find((t: any) => t.name === "rn_tap");
    expect(tap.annotations).toEqual({ readOnlyHint: false, destructiveHint: false, openWorldHint: false });
    expect(tap._meta).toEqual({ "anthropic/alwaysLoad": true });
  });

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
    await ask("tools/call", { name: "rn_tap", arguments: { x: 0.1, y: 0.1 } });
    expect(requests).toHaveLength(2);
    // One name for this agent in every request, so Dockside knows which screen it was last sent.
    const sessions = new Set(requests.map((r) => r.init.headers["Mcp-Session-Id"]));
    expect(sessions.size).toBe(1);
    expect([...sessions][0]).toMatch(/^[0-9a-f-]{36}$/);
    // The program it runs for, once that said its name.
    expect(requests[0].init.headers["X-Dockside-Client"]).toBeUndefined();
    await ask("initialize", { protocolVersion: "2025-06-18", clientInfo: { name: "claude-code\n", version: "2" } });
    await ask("tools/call", { name: "rn_tap", arguments: {} });
    expect(requests[2].init.headers["X-Dockside-Client"]).toBe("claude-code ");
  });

  it("gives a script's call no session, and shows it the unlisted tools", async () => {
    const { bridge, requests } = setup({ oneCall: true });
    await bridge.call("rn_tap", {});
    expect(requests[0].init.headers["Mcp-Session-Id"]).toBeUndefined();
    expect((await bridge.allTools()).map((t) => t.name)).toEqual(["rn_tap", "rn_new", "dockside_status"]);
    expect(requests[1].body.params).toEqual({ all: true });
    await expect(setup({ running: [] }).bridge.allTools()).rejects.toThrow(NOT_RUNNING);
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
    expect(textOf((await newer.ask("tools/call", { name: "rn_tap" })).result)).toContain("dockside-mcp@latest");
    expect(newer.requests).toHaveLength(0);
    const older = setup({ running: [instance({ protocol: PROTOCOL - 1, version: "0.0.1" })] });
    expect(textOf((await older.ask("tools/call", { name: "rn_tap" })).result)).toContain("Update the plugin in WebStorm");
  });

  it("reports its connection with dockside_status", async () => {
    const { ask, requests } = setup();
    const status = textOf((await ask("tools/call", { name: "dockside_status" })).result);
    expect(status).toContain("Connected to WebStorm 2026.3 (Dockside 0.2.0");
    expect(status).toContain("project /work/app");
    // What the IDE knows of the device, the app and the build tools.
    expect(requests[0].body.params).toEqual({ name: "rn_status", arguments: {} });
    expect(status).toContain("did rn_status");
  });

  it("reports what it can when the IDE is too old, fails or does not answer", async () => {
    const status = async (answer: () => any) => textOf((await setup({ answer }).ask("tools/call", { name: "dockside_status" })).result);
    const failed = (said: string) => () => ({ content: [{ type: "text", text: said }], isError: true });
    const old = await status(failed("Unknown tool rn_status."));
    expect(old).toContain("Connected to WebStorm");
    expect(old).not.toContain("rn_status");
    expect(await status(failed("No project is open in the IDE."))).toContain("The setup could not be checked: No project is open in the IDE.");
    expect(await status(() => new TypeError("fetch failed"))).toContain("Dockside did not answer (fetch failed). Restart WebStorm");
  });

  it("gives up on an IDE that hangs, and still reports the connection", async () => {
    const asked: number[] = [];
    const timeout = AbortSignal.timeout.bind(AbortSignal);
    const spy = vi.spyOn(AbortSignal, "timeout").mockImplementation((ms) => (asked.push(ms), timeout(5)));
    try {
      const fetch = ((_: string, init: any) => new Promise((_resolve, reject) => init.signal.addEventListener("abort", () => reject(init.signal.reason)))) as typeof globalThis.fetch;
      const status = textOf((await setup({ fetch }).ask("tools/call", { name: "dockside_status" })).result);
      expect(status).toContain("Connected to WebStorm 2026.3");
      expect(status).toContain("Dockside did not answer");
      expect(asked).toEqual([20_000]);
    } finally {
      spy.mockRestore();
    }
  });

  it("names VS Code when Dockside runs there", async () => {
    const vscode = instance({ ide: "vscode", version: "0.4.0" });
    const status = textOf((await setup({ running: [vscode] }).ask("tools/call", { name: "dockside_status" })).result);
    expect(status).toContain("Connected to VS Code (Dockside 0.4.0");
    const lost = setup({ running: [vscode], answer: () => new TypeError("fetch failed") });
    expect(textOf((await lost.ask("tools/call", { name: "rn_tap", arguments: {} })).result)).toContain("Is VS Code still open with /work/app?");
    const older = setup({ running: [instance({ ide: "vscode", protocol: PROTOCOL - 1, version: "0.0.1" })] });
    expect(textOf((await older.ask("tools/call", { name: "rn_tap" })).result)).toContain("Update it in VS Code");
    expect(editorName("WebStorm 2026.3.0.1")).toBe("WebStorm");
    expect(editorName("IntelliJ IDEA 2026.3")).toBe("IntelliJ IDEA");
    expect(editorName(undefined)).toBe("the IDE");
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

  it("reads an instance written by the VS Code daemon", () => {
    const dir = mkdtempSync(join(tmpdir(), "dockside-"));
    dirs.push(dir);
    writeFileSync(join(dir, "20.json"), JSON.stringify({ pid: 20, port: 47823, token: "k", protocol: PROTOCOL, version: "0.4.0", ide: "vscode", projects: [{ name: "expo-app", path: "/work/expo-app" }] }));
    const [found] = readInstances(dir, () => true);
    expect(found.ide).toBe("vscode");
    const c = choose([found, instance({ pid: 2, projects: [{ name: "other", path: "/work/other" }] })], "/work/expo-app/src");
    expect("project" in c && c.instance.pid).toBe(20);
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
