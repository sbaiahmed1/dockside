// The Logs tab's level and text filter, apart from the view so it can be tested.
import type { LogLevel, LogLine } from '../../src/protocol/generated';

const RANK: Record<LogLevel, number> = { debug: 0, log: 1, info: 2, warn: 3, error: 4 };
export const LEVELS = [
  { label: 'All levels', min: 'debug' },
  { label: 'Info and above', min: 'info' },
  { label: 'Warnings and errors', min: 'warn' },
  { label: 'Errors only', min: 'error' },
] as const satisfies readonly { label: string; min: LogLevel }[];

export interface LogFilter {
  min: LogLevel;
  text: string;
}

/** The entries the filter lets through: at [min] level or above, containing [text] (case ignored) in the message or the file. */
export function visible(entries: LogLine[], filter: LogFilter): LogLine[] {
  const needle = filter.text.trim().toLowerCase();
  return entries.filter((e) => RANK[e.level] >= RANK[filter.min]
    && (!needle || e.text.toLowerCase().includes(needle) || (e.location?.file.toLowerCase().includes(needle) ?? false)));
}
