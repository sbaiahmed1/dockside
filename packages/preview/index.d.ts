import type { ComponentType, ReactElement } from "react";

export interface PreviewOptions {
  /** A stable id; defaults to the call's source location. */
  id?: string;
  /** Shown in the IDE; defaults to the component's name. */
  title?: string;
}

/** Registers an element (or component) that the Dockside IDE plugin can show in isolation. No-op in release builds. */
export function preview(element: ReactElement | ComponentType, options?: PreviewOptions): void;
