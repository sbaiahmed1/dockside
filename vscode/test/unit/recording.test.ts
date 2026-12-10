import { describe, expect, it } from 'vitest';
import { savedText } from '../../src/recording/texts';

describe('recording notifications', () => {
  it('says whether the screenshot is on the clipboard', () => {
    expect(savedText('screenshot', true)).toBe('Screenshot saved and copied');
    expect(savedText('screenshot')).toBe('Screenshot saved');
  });

  it('names the recording and the replay', () => {
    expect(savedText('recording')).toBe('Recording saved');
    expect(savedText('replay')).toBe('Replay saved (last 30 seconds)');
  });
});
