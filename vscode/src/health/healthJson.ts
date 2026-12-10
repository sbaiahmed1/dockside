// Where a project health issue sits in package.json or app.json, and the quick fix that repairs it
// (docs/vscode/ship/expo-health-upgrade.md; the plugin's ProjectHealthInspection and its three fixes). Pure, on the
// document's text, with jsonc-parser so the edits keep the file's formatting.
import { applyEdits, findNodeAtLocation, type JSONPath, modify, type Node, parseTree } from 'jsonc-parser';
import type { HealthIssue } from '../protocol/generated';

export type Span = { offset: number; length: number };
export type TextChange = { offset: number; length: number; content: string };
export type HealthFix = { title: string; changes: TextChange[] };

const SECTIONS = ['dependencies', 'devDependencies'];

/** app.json keeps its settings under "expo", or at the top for a bare config. */
function expoPath(root: Node): JSONPath {
  return findNodeAtLocation(root, ['expo'])?.type === 'object' ? ['expo'] : [];
}

/** The index in "plugins" of [plugin]: "name" or ["name", { options }]. */
function pluginIndex(plugins: Node | undefined, plugin: string): number {
  return plugins?.children?.findIndex((entry) =>
    entry.type === 'string' ? entry.value === plugin : entry.type === 'array' && entry.children?.[0]?.value === plugin) ?? -1;
}

/** The text an issue's diagnostic underlines: the version string, the plugin name, or the "plugins" (or "expo") key. */
export function issueSpan(text: string, issue: HealthIssue): Span | undefined {
  const root = parseTree(text);
  if (!root) return undefined;
  if (issue.kind === 'version') {
    for (const section of SECTIONS) {
      const value = findNodeAtLocation(root, [section, issue.key]);
      if (value) return { offset: value.offset, length: value.length };
    }
    return undefined;
  }
  const base = expoPath(root);
  const plugins = findNodeAtLocation(root, [...base, 'plugins']);
  if (issue.kind === 'pluginMissing') {
    const entry = plugins?.children?.[pluginIndex(plugins, issue.key)];
    const name = entry?.type === 'array' ? entry.children?.[0] : entry;
    return name ? { offset: name.offset, length: name.length } : undefined;
  }
  // pluginNotListed: the key of "plugins", else of "expo", else the start of the file.
  const key = plugins?.parent?.children?.[0] ?? (base.length ? findNodeAtLocation(root, base)?.parent?.children?.[0] : undefined);
  return key ? { offset: key.offset, length: key.length } : { offset: root.offset, length: 1 };
}

/** Two spaces, or what the file's first indented line uses. */
function indentOf(text: string): { insertSpaces: boolean; tabSize: number } {
  const m = /\n([ \t]+)\S/.exec(text);
  if (m?.[1].startsWith('\t')) return { insertSpaces: false, tabSize: 1 };
  return { insertSpaces: true, tabSize: m ? m[1].length : 2 };
}

function change(text: string, path: JSONPath, value: unknown, isArrayInsertion = false): TextChange[] {
  return modify(text, path, value, { formattingOptions: { ...indentOf(text), eol: text.includes('\r\n') ? '\r\n' : '\n' }, isArrayInsertion });
}

/** The quick fix of an issue: set the expected version, remove the plugin, or add it to "plugins". */
export function fixFor(text: string, issue: HealthIssue): HealthFix | undefined {
  const root = parseTree(text);
  if (!root) return undefined;
  if (issue.kind === 'version') {
    if (!issue.expected) return undefined;
    const section = SECTIONS.find((s) => findNodeAtLocation(root, [s, issue.key]));
    return section ? { title: `Change to ${issue.expected}`, changes: change(text, [section, issue.key], issue.expected) } : undefined;
  }
  const base = expoPath(root);
  const plugins = findNodeAtLocation(root, [...base, 'plugins']);
  if (issue.kind === 'pluginMissing') {
    const index = pluginIndex(plugins, issue.key);
    return index < 0 ? undefined : { title: `Remove ${issue.key} from plugins`, changes: change(text, [...base, 'plugins', index], undefined) };
  }
  const changes = plugins?.type === 'array'
    ? change(text, [...base, 'plugins', plugins.children?.length ?? 0], issue.key, true)
    : change(text, [...base, 'plugins'], [issue.key]);
  return { title: `Add ${issue.key} to plugins`, changes };
}

/** The text after a fix (for tests and previews). */
export function applied(text: string, fix: HealthFix): string {
  return applyEdits(text, fix.changes);
}
