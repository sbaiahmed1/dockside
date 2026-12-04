import type { ComponentType, ReactElement, ReactNode } from "react";

export interface PreviewOptions {
  /** A stable id; defaults to the call's source location. */
  id?: string;
  /** Shown in the IDE; defaults to the component's name. */
  title?: string;
  /**
   * Put around the preview: the providers the component needs (Redux, navigation, theme) when it is
   * shown outside the app. The props form edits the component itself.
   */
  wrapper?: ComponentType<{ children: ReactNode }>;
  /**
   * "fill" (default): the whole screen, as a screen's content has it (the component at the top, full
   * width; flex: 1 fills the screen). "centered": full width at the component's own height, centred
   * vertically, for a button or a row.
   */
  layout?: "fill" | "centered";
  /** A fixed width, as the component has in the app (a card in a row); flex: 1 fills it. */
  width?: number;
  /** A fixed height, as the component has in the app; flex: 1 fills it. */
  height?: number;
}

/** Registers an element (or component) that the Dockside IDE plugin can show in isolation. No-op in release builds. */
export function preview(element: ReactElement | ComponentType, options?: PreviewOptions): void;

/** An argument of a command: its type, and optionally a default, a description and the values to choose from. */
export type CommandArg =
  | "string"
  | "number"
  | "boolean"
  | { type: "string" | "number" | "boolean"; default?: string | number | boolean; description?: string; choices?: string[] };

export interface CommandOptions<A extends Record<string, CommandArg> = Record<string, CommandArg>> {
  /** Shown in the IDE and given to AI agents. */
  description?: string;
  /** The arguments, by name: the IDE builds a form from them. */
  args?: A;
}

/**
 * Registers a command the Dockside IDE plugin (and AI agents, through its MCP tools) can run in the
 * app: "Log in as the test user", "Clear the cart". What the handler returns (or resolves to) is
 * shown as its result. Returns a function that removes the command. No-op in release builds.
 */
export function command(
  name: string,
  handler: (args: Record<string, string | number | boolean>) => unknown | Promise<unknown>,
  options?: CommandOptions,
): () => void;

/**
 * Registers data the Dockside IDE plugin shows in its App tab and reads again on demand: the cart,
 * the feature flags, the current user. Returns a function that removes the panel. No-op in release builds.
 */
export function panel(name: string, read: () => unknown | Promise<unknown>, options?: { description?: string }): () => void;
