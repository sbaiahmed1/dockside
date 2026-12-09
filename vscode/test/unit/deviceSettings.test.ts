import { describe, expect, it } from 'vitest';
import { isLocale, isUrl, parseCoordinates } from '../../src/settings/deviceSettings';

describe('device settings input', () => {
  it('reads a latitude and a longitude, with a comma or a space', () => {
    expect(parseCoordinates('48.8566, 2.3522')).toEqual({ latitude: 48.8566, longitude: 2.3522 });
    expect(parseCoordinates(' -33.86 151.21 ')).toEqual({ latitude: -33.86, longitude: 151.21 });
    expect(parseCoordinates('91, 0')).toBeUndefined();
    expect(parseCoordinates('0, 181')).toBeUndefined();
    expect(parseCoordinates('Paris')).toBeUndefined();
    expect(parseCoordinates('1, 2, 3')).toBeUndefined();
  });

  it('takes language tags and refuses other text', () => {
    for (const ok of ['en', 'fr-FR', 'pt_BR', 'zh-Hant-TW']) expect(isLocale(ok)).toBe(true);
    for (const bad of ['', 'french please', 'f', 'fr-']) expect(isLocale(bad)).toBe(false);
  });

  it('wants a scheme on URLs', () => {
    expect(isUrl('expoapp://explore')).toBe(true);
    expect(isUrl('https://example.com/a?b=1')).toBe(true);
    expect(isUrl('explore')).toBe(false);
    expect(isUrl('/explore')).toBe(false);
  });
});
