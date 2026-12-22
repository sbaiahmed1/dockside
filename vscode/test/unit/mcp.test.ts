import { describe, expect, it, vi } from 'vitest';
import { choices, connect, definitionHeaders, definitionVersion, type ConnectDeps } from '../../src/mcp/mcp';

const launch = { command: '/n/node', args: ['/g/dockside-mcp'], path: '/n', display: '/n/node /g/dockside-mcp', claudeCode: 'claude mcp add --scope user dockside -- /n/node /g/dockside-mcp' };

function deps(over: Partial<ConnectDeps> = {}): ConnectDeps {
  return {
    launch: vi.fn(async () => launch),
    addToClaudeCode: vi.fn(async () => ({ ok: true, message: 'Added to Claude Code for all your projects.' })),
    addToClaudeDesktop: vi.fn(async () => ({ ok: false, message: "Claude Desktop's configuration isn't valid JSON; fix it first." })),
    addToAgent: vi.fn(async (id: string) => ({ ok: true, message: `Added to ${id}.` })),
    copy: vi.fn(async () => undefined),
    ...over,
  };
}

describe('Connect an AI Agent to Dockside', () => {
  it('offers Claude, then the other agents this Mac has, then the command to copy', async () => {
    expect(choices([]).map((c) => c.label)).toEqual(['Add to Claude Code', 'Add to Claude Desktop', 'Copy the Claude Code command']);
    const codex = choices([{ id: 'codex', label: 'Codex', config: '/h/.codex/config.toml' }])[2];
    expect(codex.label).toBe('Add to Codex');
    expect(codex.detail).toContain('/h/.codex/config.toml');
    const d = deps();
    expect(await connect(codex.id, d)).toEqual({ ok: true, message: 'Added to codex.' });
    expect(d.addToAgent).toHaveBeenCalledWith('codex');
  });

  it("passes on the daemon's answer, failures included", async () => {
    const d = deps();
    expect(await connect('code', d)).toEqual({ ok: true, message: 'Added to Claude Code for all your projects.' });
    expect((await connect('desktop', d)).ok).toBe(false);
    expect(d.copy).not.toHaveBeenCalled();
  });

  it('copies the whole claude mcp add command', async () => {
    const d = deps();
    const r = await connect('copy', d);
    expect(d.copy).toHaveBeenCalledWith(launch.claudeCode);
    expect(r).toEqual({ ok: true, message: `Copied: ${launch.claudeCode}` });
  });

  it('turns a refused request into a message', async () => {
    const r = await connect('code', deps({ addToClaudeCode: async () => { throw new Error('The Dockside daemon is not running.'); } }));
    expect(r).toEqual({ ok: false, message: 'The Dockside daemon is not running.' });
  });
});

describe('the MCP server definition for VS Code chat', () => {
  it('changes version with the daemon or the tool protocol', () => {
    expect(definitionVersion({ version: '0.4.0', protocol: 1 })).toBe('0.4.0+protocol1');
    expect(definitionVersion({ version: '0.4.0', protocol: 2 })).not.toBe(definitionVersion({ version: '0.4.0', protocol: 1 }));
  });

  it('sends the key and the app folder', () => {
    expect(definitionHeaders({ token: 'abc' }, '/w/app')).toEqual({ Authorization: 'Bearer abc', 'X-Dockside-Project': '/w/app' });
    expect(definitionHeaders({ token: 'abc' }, undefined)).toEqual({ Authorization: 'Bearer abc' });
  });
});
