// js-debug's attach configuration for the daemon's DevTools proxy (docs/vscode/run-debug/debugger.md).
import type { DebugConfiguration } from 'vscode';
import type { DebugTarget } from '../protocol/generated';

/** Marks the sessions Dockside starts; its value tells them apart. */
export const SESSION_KEY = '__docksideSession';

/**
 * js-debug's attach configuration for the proxy. `node`, not `chrome`: the Chrome attacher ignores
 * `websocketAddress` and asks for a browser target Hermes does not have (spike B). No `skipFiles` for node_modules:
 * Expo serves the whole app from `/node_modules/expo-router/entry.bundle`, so every source would be skipped.
 */
export function attachConfiguration(target: DebugTarget, token: string): DebugConfiguration {
  return {
    type: 'node',
    request: 'attach',
    name: `React Native: ${target.title}`,
    websocketAddress: target.webSocketUrl,
    cwd: target.appRoot,
    sourceMaps: true,
    resolveSourceMapLocations: null,
    skipFiles: [],
    smartStep: true,
    enableContentValidation: false,
    [SESSION_KEY]: token,
  };
}
