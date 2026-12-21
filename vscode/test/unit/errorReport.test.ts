// The text Copy Error and Fix in Chat give for a JavaScript error (src/chat/errorReport.ts).
import { describe, expect, it } from 'vitest';
import type { LogLine } from '../../src/protocol/generated';
import { errorReport, fixPrompt, projectFrames } from '../../src/chat/errorReport';

const root = '/work/shop';
const entry: LogLine = {
  level: 'error',
  text: "TypeError: Cannot read property 'price' of undefined",
  timestamp: 0,
  location: { functionName: 'Total', file: `${root}/src/cart/Total.tsx`, line: 12, column: 20, projectSource: true },
  stack: [
    { functionName: 'Total', file: `${root}/src/cart/Total.tsx`, line: 12, column: 20, projectSource: true },
    { functionName: 'renderWithHooks', file: `${root}/node_modules/react-native/Libraries/Renderer/ReactFabric-dev.js`, line: 7000, column: 3, projectSource: false },
    { functionName: '', file: `${root}/src/cart/Cart.tsx`, line: 40, column: 7, projectSource: true },
  ],
};

describe('a JavaScript error for a chat', () => {
  it('lists the project frames from the app folder, says how many were left out, and names the screen', () => {
    expect(errorReport(entry, { root, route: '/cart' })).toBe([
      "TypeError: Cannot read property 'price' of undefined",
      '    at Total (src/cart/Total.tsx:12:21)',
      '    at (anonymous) (src/cart/Cart.tsx:40:8)',
      '    (1 frame in libraries and React Native left out)',
      '',
      'Screen: /cart',
    ].join('\n'));
  });

  it('says how many project frames the limit left out', () => {
    const ours = (count: number) => Array.from({ length: count }, (_, i) => ({ functionName: `f${i + 1}`, file: `${root}/src/a.ts`, line: i + 1, column: 0, projectSource: true }));
    const last = (stack: LogLine['stack']) => errorReport({ ...entry, stack }, { root }).split('\n').pop();
    expect(last([...ours(11), entry.stack[1]])).toBe("    (3 more of the project's frames and 1 frame in libraries and React Native left out)");
    expect(last(ours(9))).toBe("    (1 more of the project's frames left out)");
    expect(last(ours(8))).toBe('    at f8 (src/a.ts:8:1)');
  });

  it('asks to fix it where the project threw it', () => {
    const prompt = fixPrompt(entry, { root });
    expect(prompt.split('\n')[0]).toBe('My React Native app threw this error at src/cart/Total.tsx:12. Find the cause and fix it.');
    expect(prompt).toContain('```\nTypeError: Cannot read property');
    expect(prompt).not.toContain('Screen:');
  });

  it('falls back to the location, then to no frame at all', () => {
    const noStack = { ...entry, stack: [] };
    expect(projectFrames(noStack).map((f) => f.line)).toEqual([12]);
    const nothing = { ...entry, stack: [], location: undefined };
    expect(projectFrames(nothing)).toEqual([]);
    expect(fixPrompt(nothing).split('\n')[0]).toBe('My React Native app threw this error. Find the cause and fix it.');
    // Outside the app folder, the path stays whole.
    expect(errorReport({ ...entry, stack: [{ ...entry.stack[0], file: '/elsewhere/x.ts' }] }, { root })).toContain('(/elsewhere/x.ts:12:21)');
  });
});
