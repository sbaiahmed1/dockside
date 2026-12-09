// Messages between the extension and the Dockside panel's page (docs/vscode/foundations/webview-ui.md,
// "Message bus"). Requests use the daemon's method names and are forwarded to it; `view.*` stay in the extension.

/** What the page needs to start, written into it. */
export interface ViewConfig {
  /** The frame socket, when the daemon runs. */
  frames?: { port: number; key: string };
  /** Why the panel cannot work yet (no app, untrusted workspace, daemon stopped…). */
  blocked?: string;
}

export type ToExtension =
  | { type: 'ready' }
  | { type: 'request'; id: number; method: string; params: unknown }
  | { type: 'subscribe'; events: string[] }
  | { type: 'unsubscribe'; events: string[] }
  | { type: 'command'; command: string; args?: unknown[] };

export type ToWebview =
  | { type: 'response'; id: number; result?: unknown; error?: { code: number; message: string } }
  | { type: 'event'; event: string; payload: unknown };

/** `view/visible`: whether the panel is in front in its editor group. */
export interface PanelVisible {
  visible: boolean;
}

export type OutputKind = 'metro' | 'build' | 'nativeLog';

/** `view.output`: what the Metro or Build tab shows so far; `view/output` events carry what comes next. */
export interface OutputSnapshot {
  text: string;
}
export interface OutputAppended {
  kind: OutputKind;
  text: string;
}

export type ToolGroupName = 'inspect' | 'data' | 'output' | 'ship';

/** The groups and their tools, in the order of the JetBrains tool window (DocksideToolWindowFactory). */
export const TOOL_GROUPS: Record<ToolGroupName, { title: string; tools: string[] }> = {
  inspect: { title: 'Inspect', tools: ['Styles', 'Components', 'Accessibility', 'Previews', 'Design', 'Animations'] },
  data: { title: 'Data', tools: ['Timeline', 'Logs', 'Network', 'State', 'Storage', 'Crashes', 'Performance', 'App'] },
  output: { title: 'Output', tools: ['Metro', 'Build', 'Native Logs'] },
  ship: { title: 'Ship', tools: ['Release', 'Bundle', 'EAS', 'Health', 'New Arch', 'Localization', 'Push & Links'] },
};
