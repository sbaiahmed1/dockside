// The pure parts of Inspect Element in the device view: the hover throttle, the hierarchy menu's rows and where an
// outline goes on the displayed screen.
import type { InspectResult, InspectedItem, Rect } from '../../src/protocol/generated';

/**
 * Sends the latest value with one call in flight: moves that come meanwhile replace each other, and the last one is
 * sent when the call ends (the plugin's conflated channel). [send] answers when the call is over.
 */
export class Latest<T> {
  private busy = false;
  private pending?: { value: T };

  constructor(private readonly send: (value: T) => Promise<unknown>) {}

  push(value: T): void {
    if (this.busy) {
      this.pending = { value };
      return;
    }
    this.busy = true;
    void this.send(value).catch(() => undefined).finally(() => {
      this.busy = false;
      const next = this.pending;
      this.pending = undefined;
      if (next) this.push(next.value);
    });
  }

  /** Drops what waits to be sent. */
  clear(): void {
    this.pending = undefined;
  }
}

export interface HierarchyRow {
  item: InspectedItem;
  /** `index.tsx:12`, or undefined when the bundler gave no project location. */
  where?: string;
  /** Host views are shown greyed, as in the plugin's menu. */
  host: boolean;
  primary: boolean;
}

/** The menu's rows: every component under the point, innermost first; host views only when they have a location. */
export function hierarchyRows(result: InspectResult): HierarchyRow[] {
  const components = result.components ?? [];
  const primary = result.primary !== undefined && result.primary !== null ? components[result.primary] : undefined;
  return components
    .filter((c, i) => c.location || !c.host || (result.native && i === 0))
    .map((item) => ({
      item,
      where: item.location ? `${baseName(item.location.file)}:${item.location.line}` : undefined,
      host: item.host,
      primary: item === primary,
    }));
}

function primary(result: InspectResult) {
  return result.primary !== undefined && result.primary !== null ? result.components?.[result.primary] : undefined;
}

/** The status line after a pick: why nothing opened, or undefined when it did (native UI: what it is). */
export function pickNote(result: InspectResult, opened: boolean): string | undefined {
  const first = result.components?.[0];
  if (!first) return 'No React component found there. Is the app running in development mode?';
  if (result.native) {
    const opener = primary(result);
    if (!opener) return `${first.name} is native UI: no React component draws it, and Dockside could not tell what opened it.`;
    return opened
      ? `${first.name} is native UI, opened by ${opener.name}.`
      : `${first.name} is native UI, opened by ${opener.name}, whose source could not be opened.`;
  }
  if (opened) return undefined;
  return `No source location for ${first.name}.`;
}

export interface Box {
  left: number;
  top: number;
  width: number;
  height: number;
}

/** [rect] (fractions of the app's root view) on the screen displayed at [screen], in CSS pixels. */
export function placeRect(rect: Rect, screen: Box): Box {
  return {
    left: screen.left + rect.x * screen.width,
    top: screen.top + rect.y * screen.height,
    width: rect.width * screen.width,
    height: rect.height * screen.height,
  };
}

function baseName(path: string): string {
  return path.slice(path.lastIndexOf('/') + 1);
}
