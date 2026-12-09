import { describe, expect, it } from 'vitest';
import { CLEAR, OutputBuffer, toTerminal } from '../../src/run/OutputBuffer';

describe('toTerminal', () => {
  it('turns lone line feeds into CRLF and leaves CRLF alone', () => {
    expect(toTerminal('a\nb\r\nc\n')).toBe('a\r\nb\r\nc\r\n');
  });
  it('keeps a progress line that redraws itself with CR', () => {
    expect(toTerminal('10%\r20%\r')).toBe('10%\r20%\r');
  });
  it('does not double a CRLF split between two pieces', () => {
    expect(toTerminal('\nnext', true)).toBe('\nnext');
  });
});

describe('OutputBuffer', () => {
  it('replays everything since the last reset', () => {
    const b = new OutputBuffer();
    b.append('old\n');
    expect(b.reset('$ npx expo start\n')).toBe(CLEAR + '$ npx expo start\r\n');
    b.append('one\r');
    b.append('\ntwo\n');
    expect(b.text()).toBe('$ npx expo start\r\none\r\ntwo\r\n');
  });
  it('drops the oldest pieces past its limit, keeping the newest', () => {
    const b = new OutputBuffer(10);
    for (let i = 0; i < 6; i++) b.append(`line${i}`);
    expect(b.text()).toBe('line4line5');
  });
});
