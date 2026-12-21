import { mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { Bridge, PROTOCOL, type Tool } from "./bridge.js";
import { readInstances } from "./instances.js";

/**
 * dockside-mcp: an MCP server on stdio that connects agents such as Claude Code and Claude Desktop
 * to Dockside running in WebStorm or VS Code.
 *
 *   claude mcp add dockside -- npx -y dockside-mcp
 */

function readJson(url: URL): any {
  return JSON.parse(readFileSync(url, "utf8"));
}

const pkg = readJson(new URL("../package.json", import.meta.url));
const shipped = readJson(new URL("../tools.json", import.meta.url));
const cacheFile = join(homedir(), ".dockside", "tools-cache.json");

function write(message: object) {
  process.stdout.write(JSON.stringify(message) + "\n");
}

const bridge = new Bridge({
  instances: () => readInstances(),
  wanted: process.env.DOCKSIDE_PROJECT || process.cwd(),
  fetch: globalThis.fetch,
  notify: write,
  snapshot: shipped.protocol === PROTOCOL ? (shipped.tools as Tool[]) : [],
  instructions: typeof shipped.instructions === "string" ? shipped.instructions : undefined,
  cache: {
    read() {
      try {
        const cached = JSON.parse(readFileSync(cacheFile, "utf8"));
        return cached.protocol === PROTOCOL ? (cached.tools as Tool[]) : null;
      } catch {
        return null;
      }
    },
    write(tools) {
      try {
        mkdirSync(join(homedir(), ".dockside"), { recursive: true });
        const temp = `${cacheFile}.${process.pid}.tmp`;
        writeFileSync(temp, JSON.stringify({ protocol: PROTOCOL, tools }));
        renameSync(temp, cacheFile);
      } catch {
        // Only a cache.
      }
    },
  },
  version: pkg.version,
});

let pending = 0;
let closed = false;
const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
lines.on("line", async (line) => {
  if (!line.trim()) return;
  let message: any;
  try {
    message = JSON.parse(line);
  } catch {
    write({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "Not JSON." } });
    return;
  }
  pending++;
  try {
    const answer = await bridge.handle(message);
    if (answer) write(answer);
  } finally {
    pending--;
    if (closed && pending === 0) process.exit(0);
  }
});
// The client went away: finish what was asked, then stop.
lines.on("close", () => {
  closed = true;
  if (pending === 0) process.exit(0);
});

setInterval(() => {
  bridge.poll().catch(() => {});
}, 3000).unref();
