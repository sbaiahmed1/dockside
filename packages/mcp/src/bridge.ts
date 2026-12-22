import { randomUUID } from "node:crypto";
import { choose, editorName, NOT_RUNNING, type Choice, type Instance } from "./instances.js";

/** Version of what this package and the Dockside plugin say to each other (DocksideTools.PROTOCOL). */
export const PROTOCOL = 1;

/** MCP versions answered in; the newest is offered to a client asking for another. */
export const MCP_VERSIONS = ["2024-11-05", "2025-03-26", "2025-06-18"];

export interface Tool {
  name: string;
  description?: string;
  inputSchema: object;
  annotations?: object;
  _meta?: object;
}

export interface Deps {
  /** The running Dockside instances, read again on each use. */
  instances(): Instance[];
  /** Where the agent works: picks the project (DOCKSIDE_PROJECT, else the current folder). */
  wanted: string;
  fetch: typeof fetch;
  /** Sends a message to the client (a notification). */
  notify(message: object): void;
  /** The tools as this package was built with, for when the IDE is closed. */
  snapshot: Tool[];
  /** What the plugin says about its tools as a whole (shipped with them in tools.json). */
  instructions?: string;
  /** The tools as last read from the plugin. */
  cache: { read(): Tool[] | null; write(tools: Tool[]): void };
  version: string;
  /**
   * Run for one call, by a script. It gives no session: the next call would be another agent to Dockside, kept off the
   * device for a minute by this one, and a script wants the whole screen, not what changed since a call before.
   */
  oneCall?: boolean;
}

type Message = { jsonrpc?: string; id?: string | number | null; method?: string; params?: any };

const STATUS_TOOL: Tool = {
  name: "dockside_status",
  description:
    "Checks the setup: the IDE and project this connects to and the versions, then whether a device is shown, the app runs, and Xcode and the Android SDK are found. Call it when other tools fail or say Dockside isn't running.",
  inputSchema: { type: "object", properties: {}, required: [] },
  annotations: { readOnlyHint: true, openWorldHint: false },
};

const CALL_TIMEOUT = 20 * 60 * 1000;
/** The status is asked for when something is wrong, so it does not wait for an IDE that hangs. */
const STATUS_TIMEOUT = 20 * 1000;

/**
 * An MCP server for agents such as Claude, standing in for the Dockside plugin: it finds the
 * running plugin (see instances.ts) and passes the tool calls on to it. The plugin may start, stop
 * or restart at any time; each call finds it again.
 */
export class Bridge {
  private nextId = 1;
  /** Names this agent to Dockside, which then sends it only what changed since the screen it last sent it. */
  private readonly session = randomUUID();
  /** The program this runs for, as it named itself: told to another agent that wants the same device. */
  private client: string | null = null;
  private listed: string | null = null;
  private connection: string | null = null;

  constructor(private readonly deps: Deps) {}

  /** The answer to a message from the client, or null for a notification. */
  async handle(message: Message): Promise<object | null> {
    const { id, method, params } = message;
    if (id === undefined || id === null) return null;
    try {
      return { jsonrpc: "2.0", id, result: await this.result(method ?? "", params ?? {}) };
    } catch (e) {
      const error = e instanceof RpcError ? e : new RpcError(-32603, (e as Error).message ?? String(e));
      return { jsonrpc: "2.0", id, error: { code: error.code, message: error.message } };
    }
  }

  private async result(method: string, params: any): Promise<object> {
    switch (method) {
      case "initialize":
        if (typeof params.clientInfo?.name === "string") this.client = params.clientInfo.name.replace(/[^\x20-\x7e]/g, " ").slice(0, 60);
        return {
          protocolVersion: MCP_VERSIONS.includes(params.protocolVersion) ? params.protocolVersion : MCP_VERSIONS[MCP_VERSIONS.length - 1],
          capabilities: { tools: { listChanged: true } },
          serverInfo: { name: "dockside", version: this.deps.version },
          instructions:
            this.deps.instructions ??
            "Tools of Dockside, the React Native and Expo plugin for WebStorm and VS Code: see and drive the iOS simulator or Android emulator, run the app, read its logs and network traffic, inspect components. WebStorm or VS Code must be open with the project.",
        };
      case "ping":
        return {};
      case "tools/list": {
        const tools = await this.tools();
        this.listed = JSON.stringify(tools);
        return { tools };
      }
      case "tools/call":
        return this.call(String(params.name ?? ""), params.arguments ?? {});
      default:
        throw new RpcError(-32601, `Unknown method ${method}.`);
    }
  }

  private choice(): Choice {
    return choose(this.deps.instances(), this.deps.wanted);
  }

  /** Why the chosen instance can't be used with this package, if it can't. */
  private mismatch(instance: Instance): string | null {
    if (instance.protocol === PROTOCOL) return null;
    const vscode = instance.ide === "vscode";
    const dockside = vscode ? "the Dockside extension" : "the Dockside plugin";
    return instance.protocol > PROTOCOL
      ? `This dockside-mcp (${this.deps.version}) is older than ${dockside} (${instance.version}). Update it: restart your MCP client so npx fetches dockside-mcp@latest, or run npm install -g dockside-mcp@latest if you installed it.`
      : vscode
        ? `The Dockside extension (${instance.version}) is older than dockside-mcp (${this.deps.version}). Update it in VS Code: Extensions view.`
        : `The Dockside plugin (${instance.version}) is older than dockside-mcp (${this.deps.version}). Update the plugin in ${editorName(instance.ide)}: Settings | Plugins.`;
  }

  /** Every tool of the running Dockside, those it does not list to agents included. */
  async allTools(): Promise<Tool[]> {
    const choice = this.choice();
    if ("error" in choice) throw new Error(choice.error);
    const mismatch = this.mismatch(choice.instance);
    if (mismatch) throw new Error(mismatch);
    return [...(await this.post(choice.instance, choice.project.path, "tools/list", { all: true })).tools, STATUS_TOOL];
  }

  private async post(instance: Instance, project: string, method: string, params: object, timeout = CALL_TIMEOUT): Promise<any> {
    const response = await this.deps.fetch(`http://127.0.0.1:${instance.port}/mcp`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json",
        Authorization: `Bearer ${instance.token}`,
        "X-Dockside-Project": project,
        ...(this.deps.oneCall ? {} : { "Mcp-Session-Id": this.session }),
        ...(this.client ? { "X-Dockside-Client": this.client } : {}),
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: this.nextId++, method, params }),
      signal: AbortSignal.timeout(timeout),
    });
    if (!response.ok) throw new Error(`Dockside answered ${response.status}.`);
    const body = (await response.json()) as any;
    if (body.error) throw new Error(body.error.message ?? "Dockside refused the request.");
    return body.result;
  }

  /** The plugin's tools when it runs, else the ones last seen, else the ones this package shipped with. */
  private async tools(): Promise<Tool[]> {
    const choice = this.choice();
    if ("instance" in choice && !this.mismatch(choice.instance)) {
      try {
        const result = await this.post(choice.instance, choice.project.path, "tools/list", {});
        const tools = result.tools as Tool[];
        this.deps.cache.write(tools);
        return [...tools, STATUS_TOOL];
      } catch {
        // Fall back below.
      }
    }
    return [...(this.deps.cache.read() ?? this.deps.snapshot), STATUS_TOOL];
  }

  async call(name: string, args: object): Promise<ToolResult> {
    if (name === STATUS_TOOL.name) return text(await this.status());
    const choice = this.choice();
    if ("error" in choice) return failure(choice.error);
    const mismatch = this.mismatch(choice.instance);
    if (mismatch) return failure(mismatch);
    try {
      return await this.post(choice.instance, choice.project.path, "tools/call", { name, arguments: args });
    } catch (e) {
      const why = (e as Error).name === "TimeoutError" ? "did not answer in time" : `could not be reached (${(e as Error).message})`;
      return failure(`Dockside ${why}. Is ${editorName(choice.instance.ide)} still open with ${choice.project.path}?`);
    }
  }

  private async status(): Promise<string> {
    const instances = this.deps.instances();
    const choice = choose(instances, this.deps.wanted);
    const lines = [`dockside-mcp ${this.deps.version} (protocol ${PROTOCOL}), for ${this.deps.wanted}`];
    if ("error" in choice) lines.push(choice.error);
    else {
      lines.push(`Connected to ${choice.instance.ide === "vscode" ? "VS Code" : choice.instance.ide ?? "the IDE"} (Dockside ${choice.instance.version}, protocol ${choice.instance.protocol}), project ${choice.project.path}.`);
      const mismatch = this.mismatch(choice.instance);
      lines.push(...(mismatch ? [mismatch] : await this.setup(choice)));
    }
    if (instances.length > 0) {
      lines.push("Open projects: " + instances.flatMap((i) => i.projects.map((p) => p.path)).join(", "));
    }
    return lines.join("\n");
  }

  /** What Dockside says of the device, the app and the build tools; nothing from one too old to have `rn_status`. */
  private async setup(choice: { instance: Instance; project: { path: string } }): Promise<string[]> {
    try {
      const result: ToolResult = await this.post(choice.instance, choice.project.path, "tools/call", { name: "rn_status", arguments: {} }, STATUS_TIMEOUT);
      const said = result.content.map((c) => c.text ?? "").join("\n");
      if (!result.isError) return [said];
      return said.startsWith("Unknown tool") ? [] : [`The setup could not be checked: ${said}`];
    } catch (e) {
      return [`Dockside did not answer (${(e as Error).message}). Restart ${editorName(choice.instance.ide)} if that lasts.`];
    }
  }

  /**
   * Checks whether Dockside started, stopped or changed, and tells the client the tools changed if
   * they did (Claude then lists them again).
   */
  async poll(): Promise<void> {
    const choice = this.choice();
    const key = "instance" in choice ? `${choice.instance.pid}:${choice.instance.port}:${choice.instance.protocol}` : "none";
    if (key === this.connection) return;
    this.connection = key;
    if (this.listed === null) return;
    const now = JSON.stringify(await this.tools());
    if (now !== this.listed) {
      this.listed = now;
      this.deps.notify({ jsonrpc: "2.0", method: "notifications/tools/list_changed" });
    }
  }
}

class RpcError extends Error {
  constructor(readonly code: number, message: string) {
    super(message);
  }
}

export interface ToolResult {
  content: { type: string; text?: string }[];
  isError?: boolean;
}

function text(message: string): ToolResult {
  return { content: [{ type: "text", text: message }], isError: false };
}

function failure(message: string): ToolResult {
  return { content: [{ type: "text", text: message }], isError: true };
}

export { NOT_RUNNING };
