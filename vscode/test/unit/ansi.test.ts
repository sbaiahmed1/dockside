import { describe, expect, it } from 'vitest';
import { AnsiText, color256, type Line } from '../../webview/output/ansi';

const text = (lines: Line[]) => lines.map((l) => l.map((s) => s.text).join(''));

describe('AnsiText', () => {
  it('splits lines on LF and CRLF, keeping the unfinished one', () => {
    const t = new AnsiText();
    t.write('one\r\ntwo\nthr');
    t.write('ee');
    expect(text(t.lines())).toEqual(['one', 'two', 'three']);
  });

  it('styles text with SGR codes and resets them', () => {
    const t = new AnsiText();
    t.write('\x1b[1;32mok\x1b[0m done\n');
    const [line] = t.lines();
    expect(line[0]).toEqual({ text: 'ok', style: { bold: true, fg: 'var(--vscode-terminal-ansiGreen)' } });
    expect(line[1]).toEqual({ text: ' done', style: {} });
  });

  it('reads bright, 256 and RGB colours', () => {
    const t = new AnsiText();
    t.write('\x1b[91ma\x1b[38;5;196mb\x1b[48;2;1;2;3mc\n');
    const [line] = t.lines();
    expect(line.map((s) => s.style)).toEqual([
      { fg: 'var(--vscode-terminal-ansiBrightRed)' },
      { fg: 'rgb(255, 0, 0)' },
      { fg: 'rgb(255, 0, 0)', bg: 'rgb(1, 2, 3)' },
    ]);
    expect(color256(244)).toBe('rgb(128, 128, 128)');
  });

  it('redraws a progress line after CR, and erases a line with ESC [ K', () => {
    const t = new AnsiText();
    t.write('10%\r20%\r');
    t.write('30%\nnext\x1b[2K\rdone\n');
    expect(text(t.lines())).toEqual(['30%', 'done']);
  });

  it('keeps an escape sequence cut between two pieces', () => {
    const t = new AnsiText();
    t.write('a\x1b[3');
    t.write('1mb\n');
    const [line] = t.lines();
    expect(line).toEqual([{ text: 'a', style: {} }, { text: 'b', style: { fg: 'var(--vscode-terminal-ansiRed)' } }]);
  });

  it('clears on ESC [ 2 J and drops titles and unknown sequences', () => {
    const t = new AnsiText();
    t.write('old\n\x1b[2J\x1b[3J\x1b[Hnew \x1b]0;title\x07x\x1b[?25ly\n');
    expect(text(t.lines())).toEqual(['new xy']);
  });

  it('keeps the newest lines past its limit', () => {
    const t = new AnsiText(3);
    for (let i = 0; i < 10; i++) t.write(`${i}\n`);
    expect(text(t.lines())).toEqual(['7', '8', '9']);
  });
});
