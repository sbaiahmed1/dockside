// Files sent to the device (dockside.sendFilesToDevice): shared by the webview and the extension host.

/** A file dropped from outside VS Code: the page is not told where it is. */
export interface DroppedFile {
  name: string;
  bytes: ArrayBuffer;
}

/** What a drop may hold, in bytes: it passes through memory on its way. */
export const MOST_DROPPED = 200 * 1024 * 1024;

/** The `file:` links of a dropped list of links; `#` starts a comment. */
export const droppedUris = (list: string): string[] => list.split(/\r?\n/).map((l) => l.trim()).filter((l) => l.startsWith('file:'));

/** The name a dropped file is given on disk: never a path. */
export const safeName = (name: string): string => name.replace(/[/\\\0]/g, '_').replace(/^\.{1,2}$/, '_') || 'file';
