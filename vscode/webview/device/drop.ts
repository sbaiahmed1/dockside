// Files dropped on the device screen, from the Finder or VS Code's Explorer, go to the device. The page is given the bytes of a Finder file, not its path; the Explorer gives paths.
import { type RefObject, useEffect, useState } from 'react';
import { droppedUris, MOST_DROPPED } from '../../src/settings/files';
import { command, requestRaw } from '../bus';

const holdsFiles = (data: DataTransfer) => data.types.some((t) => t === 'Files' || t === 'text/uri-list' || t === 'application/vnd.code.uri-list');

async function send(data: DataTransfer): Promise<void> {
  const uris = droppedUris(data.getData('application/vnd.code.uri-list') || data.getData('text/uri-list'));
  if (uris.length) return command('dockside.sendFilesToDevice', uris);
  const files = [...data.files];
  if (!files.length) return;
  if (files.reduce((sum, f) => sum + f.size, 0) > MOST_DROPPED) {
    await requestRaw('view.warn', { message: 'These files are too large to drop here. Use the command "Dockside: Send Files to Device…".' });
    return;
  }
  try {
    command('dockside.sendFilesToDevice', await Promise.all(files.map(async (f) => ({ name: f.name, bytes: await f.arrayBuffer() }))));
  } catch {
    await requestRaw('view.warn', { message: 'What was dropped could not be read. Drop files, not folders.' });
  }
}

/**
 * Takes the files dropped on [screen], and says whether some are held over it.
 *
 * VS Code stops all of the page's events while files are dragged across its window, unless Shift is held, and does so too
 * when it sees the drag in the page. So the page keeps the drag to itself, before VS Code's own listeners.
 */
export function useFileDrop(screen: RefObject<HTMLElement | null>): boolean {
  const [over, setOver] = useState(false);
  useEffect(() => {
    const held = (e: DragEvent) => {
      if (!e.dataTransfer || !holdsFiles(e.dataTransfer)) return;
      e.preventDefault();
      e.stopImmediatePropagation();
      const inside = !!screen.current?.contains(e.target as Node | null);
      e.dataTransfer.dropEffect = inside ? 'copy' : 'none';
      setOver(inside);
    };
    const left = (e: DragEvent) => {
      if (!e.relatedTarget) setOver(false);
    };
    const dropped = (e: DragEvent) => {
      setOver(false);
      if (!e.dataTransfer || !holdsFiles(e.dataTransfer)) return;
      e.preventDefault();
      if (screen.current?.contains(e.target as Node | null)) void send(e.dataTransfer);
    };
    const listeners = { dragenter: held, dragover: held, dragleave: left, drop: dropped };
    for (const [type, listener] of Object.entries(listeners)) window.addEventListener(type, listener as EventListener, true);
    return () => {
      for (const [type, listener] of Object.entries(listeners)) window.removeEventListener(type, listener as EventListener, true);
    };
  }, [screen]);
  return over;
}
