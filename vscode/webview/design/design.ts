// The Design tab's texts and the overlay's geometry, without the DOM (so they are unit tested): the same wording as
// the plugin's DesignPanel, and the same placement as DesignOverlayService.difference (the design scaled to the
// screen's width and drawn from the top).
import type { DesignState } from '../../src/protocol/generated';

export const EVERY_SCREEN = '*';

/** The key a design goes to: every screen, or the screen shown (none while the app is not connected). */
export function targetKey(state: DesignState | undefined, everyScreen: boolean): string | undefined {
  return everyScreen ? EVERY_SCREEN : state?.screenKey ?? undefined;
}

/** The status line under the controls. */
export function statusText(state: DesignState | undefined, everyScreen: boolean): string {
  if (!state) return 'Run the app to choose its screen.';
  const key = targetKey(state, everyScreen);
  const shown = state.shown;
  if (key === undefined) return 'Run the app to choose its screen.';
  if (!shown && Object.keys(state.settings.designs).length === 0) return 'No design yet.';
  if (!shown && !state.settings.visible && key in state.settings.designs) return 'The design is hidden.';
  if (!shown) return `No design for ${state.screenKey ?? 'this screen'}.`;
  if (shown.key === EVERY_SCREEN) return 'Showing the design for every screen.';
  return `Showing the design for ${shown.key.replace(/^preview:/, '')}.`;
}

/** Where the design goes over a screen drawn at [screen]: the full width, from the top, its height kept in proportion. */
export function designPlacement(screen: { x: number; y: number; width: number; height: number }, image: { width: number; height: number }) {
  const height = image.width > 0 ? (image.height * screen.width) / image.width : 0;
  return { x: screen.x, y: screen.y, width: screen.width, height };
}
