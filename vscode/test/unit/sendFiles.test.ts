import { expect, it } from 'vitest';
import { droppedUris, safeName } from '../../src/settings/files';

it('reads the file links of a drop', () => {
  expect(droppedUris('# from the Explorer\r\nfile:///a%20b/c.png\r\nhttps://x.y/z.png\nfile:///d.pdf\n')).toEqual(['file:///a%20b/c.png', 'file:///d.pdf']);
  expect(droppedUris('')).toEqual([]);
});

it('keeps a dropped name inside its folder', () => {
  expect(['../../x', '..', 'a:b.png', ''].map(safeName)).toEqual(['.._.._x', '_', 'a:b.png', 'file']);
});
