// How the device screen looks to people who see colour differently or see less sharply (the plugin's ColorVision):
// the colour-blindness simulations of Machado, Oliveira and Fernandes (2009) at full severity, greyscale and a blur.
// In the webview it is a CSS filter on the screen's canvas: an SVG feColorMatrix, or blur() for low vision.

export type VisionMode = 'normal' | 'protanopia' | 'deuteranopia' | 'tritanopia' | 'greyscale' | 'lowVision';

export const VISION_MODES: { mode: VisionMode; label: string; description: string }[] = [
  { mode: 'normal', label: 'Normal Vision', description: 'Show the screen as it is' },
  { mode: 'protanopia', label: 'Protanopia', description: 'No red cones (about 1% of men): red looks dark and is confused with green' },
  { mode: 'deuteranopia', label: 'Deuteranopia', description: 'No green cones (about 1% of men): red and green are confused' },
  { mode: 'tritanopia', label: 'Tritanopia', description: 'No blue cones (rare): blue and green, yellow and pink are confused' },
  { mode: 'greyscale', label: 'Greyscale', description: 'No colour vision: only lightness differs' },
  { mode: 'lowVision', label: 'Blurred (Low Vision)', description: 'Reduced sharpness: small text and thin lines become hard to read' },
];

/** Row by row: red, green, blue out of red, green, blue in. */
export const MATRICES: Partial<Record<VisionMode, number[]>> = {
  protanopia: [0.152286, 1.052583, -0.204868, 0.114503, 0.786281, 0.099216, -0.003882, -0.048116, 1.051998],
  deuteranopia: [0.367322, 0.860646, -0.227968, 0.280085, 0.672501, 0.047413, -0.011820, 0.042940, 0.968881],
  tritanopia: [1.255528, -0.076749, -0.178779, -0.078411, 0.930809, 0.147602, 0.004733, 0.691367, 0.303900],
  greyscale: [0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722],
};

/** One pixel (0xRRGGBB) as seen in [mode]: what the filter does, for the tests. */
export function pixel(rgb: number, mode: VisionMode): number {
  const m = MATRICES[mode];
  if (!m) return rgb & 0xffffff;
  const r = (rgb >> 16) & 255;
  const g = (rgb >> 8) & 255;
  const b = rgb & 255;
  const c = (v: number) => Math.min(255, Math.max(0, Math.trunc(v)));
  return (c(m[0] * r + m[1] * g + m[2] * b) << 16) | (c(m[3] * r + m[4] * g + m[5] * b) << 8) | c(m[6] * r + m[7] * g + m[8] * b);
}

/** The `values` of an SVG feColorMatrix (4×5, alpha kept). */
export function matrixValues(mode: VisionMode): string | undefined {
  const m = MATRICES[mode];
  if (!m) return undefined;
  return [...m.slice(0, 3), 0, 0, ...m.slice(3, 6), 0, 0, ...m.slice(6, 9), 0, 0, 0, 0, 0, 1, 0].join(' ');
}

/**
 * The CSS filter of the screen [width] CSS pixels wide. Low vision loses what is smaller than about a sixth of
 * the detail (6/36, 20/120 acuity): the plugin scales down to a sixth and back; a blur of that size does the same.
 */
export function cssFilter(mode: VisionMode, width: number): string | undefined {
  if (mode === 'normal') return undefined;
  if (mode === 'lowVision') return `blur(${Math.max(1, Math.round(width / 160))}px)`;
  return `url(#dockside-vision-${mode})`;
}

export function isVisionMode(v: unknown): v is VisionMode {
  return VISION_MODES.some((m) => m.mode === v);
}
