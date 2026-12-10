// Ship → Release → App Size (docs/vscode/ship/app-size.md), as the plugin's SizeView shows a report: categories with
// their share of the total and their change since the previous report, then their largest files.
import type { AppSizeBuild, AppSizeReport, AppSizeSnapshot } from '../protocol/generated';

/** Posted to the tab by the extension: an analysis started, or ended (with why the build could not be read). */
export type SizeRunState = { kind: 'size'; running: boolean; file?: string; error?: string };

/** core's AppSize.format: 1.23 GB, 4.5 MB, 120 KB, 900 B (decimal units, as the stores show sizes). */
export function formatSize(bytes: number): string {
  if (bytes >= 1_000_000_000) return `${(bytes / 1e9).toFixed(2)} GB`;
  if (bytes >= 1_000_000) return `${(bytes / 1e6).toFixed(1)} MB`;
  if (bytes >= 1_000) return `${(bytes / 1e3).toFixed(0)} KB`;
  return `${bytes} B`;
}

/** "+1.2 MB" or "−300 KB" (a minus sign, as the plugin writes it). */
export function formatDelta(bytes: number): string {
  return `${bytes >= 0 ? '+' : '−'}${formatSize(Math.abs(bytes))}`;
}

export function formatShare(share: number): string {
  return `${(share * 100).toFixed(1)}%`;
}

export const fileName = (path: string) => path.split(/[\\/]/).pop() ?? path;

export type SizeRow = { name: string; compressed: number; raw: number; share: number; delta?: number };
export type SizeCategoryRow = SizeRow & { items: SizeRow[] };

/** Categories (largest first, as the report has them) and their files; the files past the first 200 in one row. */
export function rowsOf(report: AppSizeReport, previous?: AppSizeSnapshot): SizeCategoryRow[] {
  const total = Math.max(report.compressed, 1);
  return report.categories.map((c) => ({
    name: c.name,
    compressed: c.compressed,
    raw: c.raw,
    share: c.compressed / total,
    delta: previous ? c.compressed - (previous.categories[c.name] ?? 0) : undefined,
    items: [
      ...c.items.map((i) => ({ name: i.path, compressed: i.compressed, raw: i.raw, share: i.compressed / total })),
      ...(c.more ? [{ name: `${c.more.count} more…`, compressed: c.more.compressed, raw: c.more.raw, share: 0 }] : []),
    ],
  }));
}

/** The header's second line: sizes, the AAB's download estimate, the change since the previous report. */
export function sizesLine(report: AppSizeReport, previous?: AppSizeSnapshot): string {
  const parts = [`${formatSize(report.compressed)} compressed`, `${formatSize(report.raw)} uncompressed`];
  if (report.download != null) parts.push(`about ${formatSize(report.download)} downloaded`);
  if (previous) parts.push(`${formatDelta(report.compressed - previous.compressed)} since ${fileName(previous.file)}`);
  return parts.join(' · ');
}

/** A Recent Builds entry: the path relative to the project, else with `~` for the home folder. */
export function buildPath(build: AppSizeBuild, root: string | undefined, home: string | undefined): string {
  const sep = build.path.includes('\\') ? '\\' : '/';
  if (root && build.path.startsWith(root + sep)) return build.path.slice(root.length + 1);
  if (home && build.path.startsWith(home + sep)) return `~${build.path.slice(home.length)}`;
  return build.path;
}

/** "9 Dec 14:05", as the plugin's list dates a build. */
export function buildDate(modified: number): string {
  const d = new Date(modified);
  const month = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'][d.getMonth()];
  return `${d.getDate()} ${month} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

/** The extensions a built app has; `.app` and `.xcarchive` are folders. */
export const APP_EXTENSIONS = ['apk', 'aab', 'ipa', 'app', 'xcarchive'];
