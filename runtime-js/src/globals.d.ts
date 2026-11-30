/** Set at bundle time; a different build replaces an installed runtime. */
declare const __DOCKSIDE_BUILD__: string;

// Timers available in React Native's JS environment (no DOM or Node typings are loaded).
declare function setTimeout(callback: () => void, ms?: number): unknown;
declare function clearTimeout(handle: unknown): void;
