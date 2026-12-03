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
}

/** Registers an element (or component) that the Dockside IDE plugin can show in isolation. No-op in release builds. */
export function preview(element: ReactElement | ComponentType, options?: PreviewOptions): void;
