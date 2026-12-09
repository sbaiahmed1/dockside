// The Design tab's texts and the overlay's placement (the plugin's DesignPanel and DesignOverlayService.difference).
import { describe, expect, it } from 'vitest';
import type { DesignState } from '../../src/protocol/generated';
import { designPlacement, statusText, targetKey } from '../../webview/design/design';

const settings = (designs: Record<string, string> = {}, visible = true) => ({ designs, opacity: 0.5, mode: 'OVERLAY', visible });

describe('the Design tab', () => {
  it('asks to run the app while no screen is known, except for every screen', () => {
    const state: DesignState = { settings: settings() };
    expect(statusText(state, false)).toBe('Run the app to choose its screen.');
    expect(targetKey(state, false)).toBeUndefined();
    expect(targetKey(state, true)).toBe('*');
    expect(statusText(state, true)).toBe('No design yet.');
  });

  it('says which design is shown, as the plugin does', () => {
    const home = { settings: settings({ '/': 'root-1.png' }), screenKey: '/', shown: { key: '/', file: 'root-1.png', opacity: 0.5, mode: 'OVERLAY' } };
    expect(statusText(home, false)).toBe('Showing the design for /.');
    expect(statusText({ ...home, screenKey: '/explore', shown: undefined }, false)).toBe('No design for /explore.');
    const every = { settings: settings({ '*': 'all-1.png' }), screenKey: '/explore', shown: { key: '*', file: 'all-1.png', opacity: 0.5, mode: 'OVERLAY' } };
    expect(statusText(every, false)).toBe('Showing the design for every screen.');
    const preview = { settings: settings({ 'preview:Card': 'p.png' }), screenKey: 'preview:Card', shown: { key: 'preview:Card', file: 'p.png', opacity: 0.5, mode: 'OVERLAY' } };
    expect(statusText(preview, false)).toBe('Showing the design for Card.');
    expect(statusText({ settings: settings({ '/': 'root-1.png' }, false), screenKey: '/' }, false)).toBe('The design is hidden.');
  });

  it('scales the design to the screen width, from the top', () => {
    expect(designPlacement({ x: 10, y: 20, width: 300, height: 650 }, { width: 1179, height: 2556 })).toEqual({ x: 10, y: 20, width: 300, height: (2556 * 300) / 1179 });
    expect(designPlacement({ x: 0, y: 0, width: 300, height: 650 }, { width: 600, height: 600 }).height).toBe(300);
  });
});
