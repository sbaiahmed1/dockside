// Ship → Bundle (docs/vscode/ship/bundle-analysis.md): what the plugin's BundlePanel computes, for the webview.
import type { BundleAnalysis, BundlePackage } from '../protocol/generated';

/** Posted to the tab by the extension: an analysis started or ended. */
export type BundleRunState = { running: boolean };

export type Rect = { x: number; y: number; width: number; height: number };

/** The plugin's BundlePanel.kb: "2.4 MB" from 1 MiB, else whole KiB ("625 KB"). */
export function formatBundleSize(bytes: number): string {
  return bytes >= 1_048_576 ? `${(bytes / 1_048_576).toFixed(1)} MB` : `${Math.floor(bytes / 1024)} KB`;
}

export function formatShare(bytes: number, total: number): string {
  return `${((bytes * 100) / Math.max(total, 1)).toFixed(1)}%`;
}

/** "2.4 MB minified · 120 packages · 12 KB not mapped to a source", the plugin's status line. */
export function summaryOf(a: BundleAnalysis): string {
  return `${formatBundleSize(a.totalBytes)} minified · ${a.packages.length} packages · ${formatBundleSize(a.unmappedBytes)} not mapped to a source`;
}

/** The ⚠ lines under a package: a lighter alternative, and the duplicate installs. */
export function warningsOf(p: BundlePackage): string[] {
  return [
    ...(p.advice ? [p.advice] : []),
    ...((p.copies ?? 1) > 1 ? [`${p.copies} copies installed: deduplicate (npm dedupe, or align versions).`] : []),
  ];
}

/** The treemap shows the largest 60 packages, as the plugin's does. */
export const TREEMAP_PACKAGES = 60;

/**
 * Squarified layout of [values] (largest first) in [bounds], ported from the plugin's BundlePanel.Treemap.layout
 * without its rounding to whole pixels: rows along the shorter side, each grown while it makes the rectangles squarer.
 */
export function layout(values: number[], bounds: Rect): Rect[] {
  const out: Rect[] = values.map(() => ({ x: 0, y: 0, width: 0, height: 0 }));
  let { x, y, width: w, height: h } = bounds;
  const total = values.reduce((a, b) => a + b, 0);
  if (total <= 0) return out;
  const scale = (w * h) / total;
  let i = 0;
  while (i < values.length && w > 0 && h > 0) {
    const side = Math.min(w, h);
    const worst = (row: number[]) => {
      const areas = row.map((k) => values[k] * scale);
      const sum = areas.reduce((a, b) => a + b, 0);
      const max = Math.max(...areas);
      const min = Math.min(...areas);
      return Math.max((side * side * max) / (sum * sum), (sum * sum) / (side * side * min));
    };
    let row = [i];
    let j = i + 1;
    while (j < values.length && worst([...row, j]) <= worst(row)) {
      row = [...row, j];
      j++;
    }
    const thickness = row.reduce((a, k) => a + values[k] * scale, 0) / side;
    let offset = 0;
    for (const k of row) {
      const length = (values[k] * scale) / thickness;
      out[k] = w >= h ? { x, y: y + offset, width: thickness, height: length } : { x: x + offset, y, width: length, height: thickness };
      offset += length;
    }
    if (w >= h) {
      x += thickness;
      w -= thickness;
    } else {
      y += thickness;
      h -= thickness;
    }
    i = j;
  }
  return out;
}

/** The project's own file a source path names, to open it; none for node_modules and Metro's virtual modules. */
export function projectFile(path: string, root: string | undefined): string | undefined {
  if (!root || path.includes('node_modules/') || path.startsWith('\u0000') || path.startsWith('__prelude__')) return undefined;
  const sep = root.endsWith('/') ? root : `${root}/`;
  if (path.startsWith('/')) return path.startsWith(sep) ? path : undefined;
  return path.startsWith('[') ? undefined : sep + path.replace(/^\.\//, '');
}
