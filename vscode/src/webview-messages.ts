// Messages between the extension and its webviews (docs/vscode/foundations/webview-ui.md, "Message bus").
// Requests use the daemon's method names and are forwarded to it; `view.*` stay in the extension.

export type ViewName = 'device' | 'inspect' | 'data' | 'ship';

/** What a view needs to start, written into its page. */
export interface ViewConfig {
  view: ViewName;
  /** The frame socket, when the daemon runs. */
  frames?: { port: number; key: string };
  /** Why the view cannot work yet (no app, untrusted workspace, daemon stopped…). */
  blocked?: string;
}

export type ToExtension =
  | { type: 'request'; id: number; method: string; params: unknown }
  | { type: 'subscribe'; events: string[] }
  | { type: 'unsubscribe'; events: string[] }
  | { type: 'command'; command: string; args?: unknown[] };

export type ToWebview =
  | { type: 'response'; id: number; result?: unknown; error?: { code: number; message: string } }
  | { type: 'event'; event: string; payload: unknown };

/** The tools of each group, in the order of the JetBrains tool window (DocksideToolWindowFactory). */
export const TOOL_GROUPS: Record<Exclude<ViewName, 'device'>, string[]> = {
  inspect: ['Styles', 'Components', 'Accessibility', 'Previews', 'Design', 'Animations'],
  data: ['Timeline', 'Logs', 'Network', 'State', 'Storage', 'Crashes', 'Performance', 'App'],
  ship: ['Release', 'Bundle', 'EAS', 'Health', 'New Arch', 'Localization', 'Push & Links'],
};
