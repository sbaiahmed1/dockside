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
