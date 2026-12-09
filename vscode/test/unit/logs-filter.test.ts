import { describe, expect, it } from 'vitest';
import type { LogLine } from '../../src/protocol/generated';
import { visible } from '../../webview/logs/filter';

const line = (level: LogLine['level'], text: string, file?: string): LogLine => ({
  level, text, stack: [], timestamp: 0,
  location: file ? { functionName: 'f', file, line: 1, column: 0, projectSource: true } : undefined,
});

describe('the Logs filter', () => {
  const entries = [line('debug', 'tick'), line('log', 'hello'), line('info', 'ready'), line('warn', 'Slow render', '/app/src/a.tsx'), line('error', 'Boom')];

  it('keeps the chosen level and those above it', () => {
    expect(visible(entries, { min: 'debug', text: '' })).toHaveLength(5);
    expect(visible(entries, { min: 'info', text: '' }).map((e) => e.text)).toEqual(['ready', 'Slow render', 'Boom']);
    expect(visible(entries, { min: 'warn', text: '' }).map((e) => e.text)).toEqual(['Slow render', 'Boom']);
    expect(visible(entries, { min: 'error', text: '' }).map((e) => e.text)).toEqual(['Boom']);
  });

  it('matches the text in the message or the file, case ignored', () => {
    expect(visible(entries, { min: 'debug', text: 'BOOM' }).map((e) => e.text)).toEqual(['Boom']);
    expect(visible(entries, { min: 'debug', text: 'a.tsx' }).map((e) => e.text)).toEqual(['Slow render']);
    expect(visible(entries, { min: 'debug', text: '  ' })).toHaveLength(5);
  });
});
