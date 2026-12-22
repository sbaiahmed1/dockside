// Agents (docs/vscode/agents/mcp.md): the parts of Connect an Agent and of VS Code's MCP server definition that do not
// need VS Code, so the unit tests reach them.
import type { McpAgent, McpInfo, McpLaunch, McpSetupResult } from '../protocol/generated';

export const CHOICES = [
  { id: 'code', label: 'Add to Claude Code', detail: 'Runs claude mcp add for all your projects.' },
  { id: 'desktop', label: 'Add to Claude Desktop', detail: "Adds Dockside to Claude Desktop's configuration (a copy of the old one is kept)." },
  { id: 'copy', label: 'Copy the Claude Code command', detail: 'To run it yourself in a terminal.' },
] as const;

export type Choice = (typeof CHOICES)[number]['id'] | { agent: string };

/** What to offer: Claude always, since it may be installed where Dockside does not look, and the other agents this Mac has. */
export function choices(agents: McpAgent[]): { id: Choice; label: string; detail: string }[] {
  const [code, desktop, copy] = CHOICES;
  return [code, desktop, ...agents.map((a) => ({ id: { agent: a.id }, label: `Add to ${a.label}`, detail: `Changes ${a.config} (a copy of the old one is kept).` })), copy];
}

/** What Connect an Agent needs from the daemon and the editor. */
export interface ConnectDeps {
  launch(): Promise<McpLaunch>;
  addToClaudeCode(): Promise<McpSetupResult>;
  addToClaudeDesktop(): Promise<McpSetupResult>;
  addToAgent(id: string): Promise<McpSetupResult>;
  copy(text: string): Promise<void>;
}

/** Runs [choice] and returns what to tell the developer: `ok` false is shown as an error. */
export async function connect(choice: Choice, deps: ConnectDeps): Promise<{ ok: boolean; message: string }> {
  try {
    if (typeof choice === 'object') return await deps.addToAgent(choice.agent);
    switch (choice) {
      case 'code':
        return await deps.addToClaudeCode();
      case 'desktop':
        return await deps.addToClaudeDesktop();
      case 'copy': {
        const launch = await deps.launch();
        await deps.copy(launch.claudeCode);
        return { ok: true, message: `Copied: ${launch.claudeCode}` };
      }
    }
  } catch (e) {
    return { ok: false, message: (e as Error).message };
  }
}

/** The version VS Code keeps for the server's tools: a new daemon or tool protocol makes it offer to refresh them. */
export function definitionVersion(info: Pick<McpInfo, 'version' | 'protocol'>): string {
  return `${info.version}+protocol${info.protocol}`;
}

/** The headers the daemon's endpoint wants: its key, and the app the tools work on. */
export function definitionHeaders(info: Pick<McpInfo, 'token'>, project: string | undefined): Record<string, string> {
  return { Authorization: `Bearer ${info.token}`, ...(project ? { 'X-Dockside-Project': project } : {}) };
}
