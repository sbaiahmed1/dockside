import { describe, expect, it } from "vitest";
import type { Tool } from "../src/bridge.js";
import { isCommand, run } from "../src/cli.js";

const size: Tool = {
  name: "rn_app_size",
  description: "Breaks down a build.",
  inputSchema: { type: "object", properties: { path: { type: "string", default: "", description: "The build" }, top: { type: "integer", default: 10 }, id: { type: "string" } }, required: ["id"] },
};

const bridge = (over: object = {}) => ({
  allTools: async () => [size],
  call: async (name: string, args: object) => ({ content: [{ type: "image" }, { type: "text", text: `${name} ${JSON.stringify(args)}` }], isError: false }),
  ...over,
});

describe("the commands for scripts", () => {
  it("is the MCP server without a command", () => {
    expect([[], ["--stdio"], ["call", "x"], ["--help"], ["cal"]].map(isCommand)).toEqual([false, false, true, true, true]);
  });

  it("lists the tools, and one with its arguments", async () => {
    expect(await run(["tools"], bridge())).toEqual({ code: 0, out: "rn_app_size" });
    expect((await run(["tools", "rn_app_size"], bridge())).out).toBe("rn_app_size: Breaks down a build.\n  path (string): The build\n  top (integer, 10 if left out)\n  id (string, required)");
    expect(await run(["tools", "rn_nope"], bridge())).toEqual({ code: 1, err: "Unknown tool rn_nope." });
    const closed = bridge({ allTools: async () => { throw new Error("Dockside isn't running."); } });
    expect(await run(["tools"], closed)).toEqual({ code: 1, err: "Dockside isn't running." });
  });

  it("calls a tool and prints its text, a failure on stderr with code 1", async () => {
    expect(await run(["call", "rn_tap", '{"x":0.5}'], bridge())).toEqual({ code: 0, out: 'rn_tap {"x":0.5}' });
    expect((await run(["call", "rn_logs"], bridge())).out).toBe("rn_logs {}");
    const failing = bridge({ call: async () => ({ content: [{ type: "text", text: "No device." }], isError: true }) });
    expect(await run(["call", "rn_tap"], failing)).toEqual({ code: 1, err: "No device." });
  });

  it("explains itself when asked wrongly", async () => {
    for (const json of ["{x:1}", "[1]", "null", "3"]) expect((await run(["call", "rn_tap", json], bridge())).code).toBe(2);
    for (const args of [["call"], ["cal", "rn_tap"], ["call", "rn_tap", "{}", "more"], ["tools", "a", "b"]]) expect((await run(args, bridge())).err).toContain("dockside-mcp call <tool>");
    expect((await run(["--help"], bridge())).code).toBe(0);
  });
});
