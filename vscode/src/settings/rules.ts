// What a change of the `dockside.*` settings does (docs/vscode/foundations/settings.md). No `vscode` import: the
// unit tests run it.

/**
 * - `reload`: the app folder changed: the extension finds the app again, which a window reload does.
 * - `restart`: the daemon's own launch (its path, Java runtime, options) changed.
 * - `update`: the daemon takes the new values as they are, from the next Run or attach on.
 */
export type SettingsAction = 'reload' | 'restart' | 'update';

/** The keys whose change needs more than `settings.update`, by what it needs. */
const RELOAD_KEYS = ['dockside.app.root'];
const RESTART_KEYS = ['dockside.daemon'];

/** What to do after a configuration change; [affects] is `ConfigurationChangeEvent.affectsConfiguration` for the app folder. */
export function settingsAction(affects: (section: string) => boolean): SettingsAction | undefined {
  if (!affects('dockside')) return undefined;
  if (RELOAD_KEYS.some(affects)) return 'reload';
  if (RESTART_KEYS.some(affects)) return 'restart';
  return 'update';
}

/**
 * The problem with `dockside.app.root` if it is set and has no React Native app: shown with an
 * "Open Settings" action, since the extension then finds no app at all.
 */
export function appRootProblem(configured: string, hasApp: boolean): string | undefined {
  if (!configured.trim() || hasApp) return undefined;
  return `The app folder in Dockside's settings (dockside.app.root: "${configured.trim()}") has no package.json that depends on react-native.`;
}

/** The name the design overlay reads the Figma token by (core's DesignOverlayService), through `editor.secret`. */
export const FIGMA_TOKEN = 'Figma personal access token';
