// Drawing and reading the design picture: the DOM half of design.ts.
import { designPlacement } from './design';

/** The design as the device view draws it: the picture, and the same flattened on white for Difference. */
export interface DesignLayer {
  file: string;
  image: ImageBitmap;
  /** Transparent areas made white, as DesignOverlayService.difference draws the design over white. */
  flat: ImageBitmap;
  opacity: number;
  mode: 'OVERLAY' | 'DIFFERENCE';
}

/**
 * Draws [layer] over the screen just drawn at [screen] (canvas pixels). Overlay: the design at its opacity.
 * Difference: the canvas's `difference` blend, the absolute difference of each channel, so black where the device
 * and the design match; below the design the screen is compared with white, as in the plugin.
 */
export function drawDesign(ctx: CanvasRenderingContext2D, layer: DesignLayer, screen: { x: number; y: number; width: number; height: number }): void {
  const p = designPlacement(screen, layer.image);
  ctx.save();
  ctx.beginPath();
  ctx.rect(screen.x, screen.y, screen.width, screen.height);
  ctx.clip();
  if (layer.mode === 'DIFFERENCE') {
    ctx.globalCompositeOperation = 'difference';
    ctx.drawImage(layer.flat, p.x, p.y, p.width, p.height);
    if (p.height < screen.height) {
      ctx.fillStyle = '#ffffff';
      ctx.fillRect(screen.x, screen.y + p.height, screen.width, screen.height - p.height);
    }
  } else {
    ctx.globalAlpha = layer.opacity;
    ctx.drawImage(layer.image, p.x, p.y, p.width, p.height);
  }
  ctx.restore();
}

/** Decodes a design file's bytes (from `design.image`) into the two pictures [drawDesign] uses. */
export async function loadDesign(base64: string): Promise<{ image: ImageBitmap; flat: ImageBitmap }> {
  const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
  const image = await createImageBitmap(new Blob([bytes], { type: 'image/png' }));
  const canvas = new OffscreenCanvas(image.width, image.height);
  const ctx = canvas.getContext('2d')!;
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(0, 0, image.width, image.height);
  ctx.drawImage(image, 0, 0);
  return { image, flat: canvas.transferToImageBitmap() };
}

/** The picture in a paste event (Figma's Copy as PNG, a screenshot tool), as base64; undefined when it holds none. */
export async function pastedImage(data: DataTransfer | null): Promise<string | undefined> {
  const item = [...(data?.items ?? [])].find((i) => i.kind === 'file' && i.type.startsWith('image/'));
  const file = item?.getAsFile();
  if (!file) return undefined;
  const bytes = new Uint8Array(await file.arrayBuffer());
  let binary = '';
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(binary);
}
