import type { Bridge, Tool } from "./bridge.js";

const USAGE = `dockside-mcp                      the MCP server, on stdio (what an agent starts)
dockside-mcp tools [name]         the tools of the running Dockside, or one with its arguments
dockside-mcp call <tool> [json]   runs a tool and prints its answer, e.g. call rn_app_size '{"path":"app.apk"}'

WebStorm or VS Code must be open with the project. It is found from the current folder, or DOCKSIDE_PROJECT.`;

export interface Result {
  code: number;
  out?: string;
  err?: string;
}

/** Whether [args] ask for a command: with none, or only options, this is the MCP server. */
export function isCommand(args: string[]): boolean {
  return args.length > 0 && (!args[0].startsWith("-") || args[0] === "--help" || args[0] === "-h");
}

function describe(tool: Tool): string {
  const { properties = {}, required = [] } = tool.inputSchema as { properties?: Record<string, any>; required?: string[] };
  const params = Object.entries(properties).map(
    ([name, p]) =>
      `  ${name} (${p.type}${required.includes(name) ? ", required" : p.default === undefined || p.default === "" ? "" : `, ${p.default} if left out`})${p.description ? `: ${p.description}` : ""}`,
  );
  return [`${tool.name}: ${tool.description ?? ""}`, ...params].join("\n");
}

/** Runs a command for a script: 0 when it worked, 1 when the tool failed, 2 when it was asked wrongly. */
export async function run(args: string[], bridge: Pick<Bridge, "allTools" | "call">): Promise<Result> {
  const [command, name, json, ...rest] = args;
  if (command === "--help" || command === "-h" || command === "help") return { code: 0, out: USAGE };
  if (command === "tools" && json === undefined) {
    let tools: Tool[];
    try {
      tools = await bridge.allTools();
    } catch (e) {
      return { code: 1, err: (e as Error).message };
    }
    if (name === undefined) return { code: 0, out: tools.map((t) => t.name).join("\n") };
    const tool = tools.find((t) => t.name === name);
    return tool ? { code: 0, out: describe(tool) } : { code: 1, err: `Unknown tool ${name}.` };
  }
  if (command === "call" && name !== undefined && rest.length === 0) {
    let parsed: unknown;
    try {
      parsed = JSON.parse(json ?? "{}");
    } catch {
      parsed = null;
    }
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) return { code: 2, err: `The arguments must be a JSON object, such as '{"x":0.5,"y":0.5}'.` };
    const result = await bridge.call(name, parsed);
    const text = result.content.flatMap((c) => (c.type === "text" && c.text !== undefined ? [c.text] : [])).join("\n");
    return result.isError ? { code: 1, err: text } : { code: 0, out: text };
  }
  return { code: 2, err: USAGE };
}
