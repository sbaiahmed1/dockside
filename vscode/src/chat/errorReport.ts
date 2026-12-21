// The text of a JavaScript error for a person or a chat: its message, the project's own frames (paths from the app's
// folder) and the screen it happened on. Pure, so the extension and the tests share it.
import type { Frame, LogLine } from '../protocol/generated';

/** Project frames listed (the Logs view shows as many). */
export const MAX_FRAMES = 8;

export function relativePath(file: string, root?: string): string {
  if (!root) return file;
  const base = root.endsWith('/') ? root : `${root}/`;
  return file.startsWith(base) ? file.slice(base.length) : file;
}

/** Frame columns are zero-based; people read them from 1, as the Debug Console does. */
function frameText(f: Frame, root?: string): string {
  return `    at ${f.functionName || '(anonymous)'} (${relativePath(f.file, root)}:${f.line}:${f.column + 1})`;
}

/** The project's own frames, innermost first; the error's own location when the stack has none. */
export function projectFrames(entry: LogLine): Frame[] {
  const frames = entry.stack.filter((f) => f.projectSource);
  if (frames.length) return frames.slice(0, MAX_FRAMES);
  return entry.location?.projectSource ? [entry.location] : [];
}

/** The error as it would be pasted into an issue. */
export function errorReport(entry: LogLine, options: { root?: string; route?: string } = {}): string {
  const frames = projectFrames(entry);
  const ours = entry.stack.filter((f) => f.projectSource).length;
  const others = entry.stack.length - ours;
  const lines = [entry.text.trimEnd(), ...frames.map((f) => frameText(f, options.root))];
  const left: string[] = [];
  if (ours > MAX_FRAMES) left.push(`${ours - MAX_FRAMES} more of the project's frames`);
  if (others > 0) left.push(`${others} frame${others === 1 ? '' : 's'} in libraries and React Native`);
  if (left.length) lines.push(`    (${left.join(' and ')} left out)`);
  if (options.route) lines.push('', `Screen: ${options.route}`);
  return lines.join('\n');
}

/** What the chat is asked: fix the error where the app's own code threw it. */
export function fixPrompt(entry: LogLine, options: { root?: string; route?: string } = {}): string {
  const where = projectFrames(entry)[0];
  const intro = where
    ? `My React Native app threw this error at ${relativePath(where.file, options.root)}:${where.line}. Find the cause and fix it.`
    : 'My React Native app threw this error. Find the cause and fix it.';
  return `${intro}\n\n\`\`\`\n${errorReport(entry, options)}\n\`\`\``;
}
