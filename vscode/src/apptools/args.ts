// The App tab's pure parts (docs/vscode/understand/app-tab.md): an argument's starting text, the check of what is
// typed (the daemon reads it with core's AppToolsService.value, the same rule), and the texts the tab shows.
import type { AppArgInfo, AppCommandInfo, AppPanelInfo } from '../protocol/generated';

/** What the tab is told: read again, or run a command / read a panel by name. */
export type AppToolsAction = { action: 'refresh' } | { action: 'run'; name: string; args: Record<string, string> } | { action: 'read'; name: string };

export type AppEntry = { kind: 'command'; item: AppCommandInfo } | { kind: 'panel'; item: AppPanelInfo };

export const NOT_CONNECTED = 'Run the app to see its commands and panels';
export const NOTHING_REGISTERED = 'No commands or panels';
export const REGISTER_HINT = 'Register them in the app with command() and panel() from dockside-preview';
export const NOTHING_RETURNED = 'Nothing returned';

/** A stable key for an entry, so the same one stays selected after a refresh. */
export const entryKey = (e: AppEntry) => `${e.kind}:${e.item.name}`;

export function entriesOf(commands: AppCommandInfo[] = [], panels: AppPanelInfo[] = []): AppEntry[] {
  return [...commands.map((item) => ({ kind: 'command' as const, item })), ...panels.map((item) => ({ kind: 'panel' as const, item }))];
}

/** The field's text at first: the default, or for a choice list without one its first choice. */
export function initialText(arg: AppArgInfo): string {
  if (arg.type === 'boolean') return arg.default === 'true' ? 'true' : 'false';
  if (arg.default != null) return arg.default;
  return arg.choices?.length ? arg.choices[0] : '';
}

/** Why the text does not fit the argument's type, or undefined. An empty number or boolean takes its default. */
export function argError(arg: AppArgInfo, text: string): string | undefined {
  const t = text.trim();
  if (arg.type === 'number' && t !== '' && !Number.isFinite(Number(t))) return `${arg.name} must be a number.`;
  if (arg.type === 'boolean' && t !== '' && !['true', 'false'].includes(t.toLowerCase())) return `${arg.name} must be a boolean.`;
  return undefined;
}

/** The first argument that does not fit, as its message. */
export function formError(args: AppArgInfo[], texts: Record<string, string>): string | undefined {
  for (const a of args) {
    const e = argError(a, texts[a.name] ?? '');
    if (e) return e;
  }
  return undefined;
}

/** What the result pane shows: the value parsed, or undefined for "Nothing returned". */
export function resultValue(json: string | undefined): unknown {
  if (json == null) return undefined;
  try {
    const v = JSON.parse(json);
    return v === null ? undefined : v;
  } catch {
    return json;
  }
}

/** The status after an answer. */
export function doneText(kind: AppEntry['kind']): string | undefined {
  return kind === 'command' ? 'Done.' : undefined;
}
