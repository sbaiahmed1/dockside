// Agents in VS Code (docs/vscode/agents/mcp.md; the plugin's ConnectClaudeAction and DocksideMcpToolset): Connect an
// Agent to Dockside, and Dockside's tools in VS Code's own chat through an MCP server definition pointing at the
// daemon's endpoint.
import * as vscode from 'vscode';
import type { DaemonClient, DaemonState } from '../daemon/DaemonClient';
import type { McpInfo } from '../protocol/generated';
import { choices, connect, definitionHeaders, definitionVersion } from './mcp';

const PROVIDER = 'dockside.mcp';
const LABEL = 'Dockside';
const START_TIMEOUT_MS = 120_000;

export class McpControl implements vscode.Disposable {
  private readonly disposables: vscode.Disposable[] = [];
  private readonly changed = new vscode.EventEmitter<void>();

  constructor(
    private readonly daemon: () => DaemonClient | undefined,
    onDaemonChanged: vscode.Event<DaemonState>,
    /** The app's folder: the tools work on it. */
    private readonly project: () => string | undefined,
  ) {
    this.disposables.push(
      this.changed,
      vscode.commands.registerCommand('dockside.connectClaude', () => this.connectClaude()),
      // A new daemon has a new port and key; a stopped one has no server.
      onDaemonChanged((state) => { if (state.kind === 'running' || state.kind === 'stopped' || state.kind === 'failed') this.changed.fire(); }),
      vscode.workspace.onDidChangeConfiguration((e) => { if (e.affectsConfiguration('dockside.mcp.provideToVsCodeChat')) this.changed.fire(); }),
    );
    // VS Code forks without the API still reach Dockside through dockside-mcp.
    if (typeof vscode.lm?.registerMcpServerDefinitionProvider === 'function') {
      this.disposables.push(vscode.lm.registerMcpServerDefinitionProvider(PROVIDER, {
        onDidChangeMcpServerDefinitions: this.changed.event,
        provideMcpServerDefinitions: () => this.definitions(),
        resolveMcpServerDefinition: (server) => this.resolve(server),
      }));
    }
  }

  private enabled(): boolean {
    return vscode.workspace.getConfiguration('dockside').get<boolean>('mcp.provideToVsCodeChat', true);
  }

  private async info(): Promise<McpInfo | undefined> {
    const client = this.daemon();
    if (client?.state.kind !== 'running') return undefined;
    return client.state.connection.request('mcp.info', {}).catch(() => undefined);
  }

  /** The servers VS Code chat gets (public for the extension's test API). */
  async definitions(): Promise<vscode.McpServerDefinition[]> {
    if (!this.enabled()) return [];
    const info = await this.info();
    if (!info) return [];
    return [new vscode.McpHttpServerDefinition(LABEL, vscode.Uri.parse(info.url), definitionHeaders(info, this.project()), definitionVersion(info))];
  }

  /** Waits for a daemon that is starting, and gives the server the endpoint's current address and key. */
  private async resolve(server: vscode.McpServerDefinition): Promise<vscode.McpServerDefinition | undefined> {
    if (!(server instanceof vscode.McpHttpServerDefinition)) return server;
    await this.running();
    const info = await this.info();
    if (!info) {
      void vscode.window.showErrorMessage("Dockside's tools are not available: the Dockside daemon is not running.");
      return undefined;
    }
    server.uri = vscode.Uri.parse(info.url);
    server.headers = definitionHeaders(info, this.project());
    return server;
  }

  private running(): Promise<void> {
    const client = this.daemon();
    if (!client || client.state.kind !== 'starting') return Promise.resolve();
    return new Promise((resolve) => {
      const timer = setTimeout(done, START_TIMEOUT_MS);
      const sub = client.onDidChangeState((s) => { if (s.kind !== 'starting') done(); });
      function done() {
        clearTimeout(timer);
        sub.dispose();
        resolve();
      }
    });
  }

  private async connectClaude(): Promise<void> {
    const client = this.daemon();
    if (client?.state.kind !== 'running') {
      void vscode.window.showErrorMessage('Connecting an agent needs the Dockside daemon: open a React Native app and wait for Dockside to start.');
      return;
    }
    const connection = client.state.connection;
    const { agents } = await connection.request('mcp.agents', {}).catch(() => ({ agents: [] }));
    const picked = await vscode.window.showQuickPick(choices(agents), { title: 'Connect an AI Agent to Dockside', placeHolder: 'The agent starts dockside-mcp, which finds Dockside in WebStorm or VS Code' });
    if (!picked) return;
    const result = await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: picked.label },
      () => connect(picked.id, {
        launch: () => connection.request('mcp.launch', {}),
        addToClaudeCode: () => connection.request('mcp.addToClaudeCode', {}),
        addToClaudeDesktop: () => connection.request('mcp.addToClaudeDesktop', {}),
        addToAgent: (id) => connection.request('mcp.addToAgent', { id }),
        copy: async (text) => { await vscode.env.clipboard.writeText(text); },
      }),
    );
    if (result.ok) void vscode.window.showInformationMessage(result.message);
    else void vscode.window.showErrorMessage(result.message);
  }

  dispose(): void {
    this.disposables.forEach((d) => d.dispose());
  }
}
