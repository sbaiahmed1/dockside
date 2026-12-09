// What the Previews tab shows and sends, without the page's bus (so it can be tested).
import type { PreviewComparison, PreviewProp, SourceLocation } from '../../src/protocol/generated';

/** `dev-lab.tsx:338` */
export function fileLine(location: SourceLocation): string {
  return `${location.file.split(/[\\/]/).pop()}:${location.line}`;
}

/** After the type in the form: a prop the element leaves out shows its default, or that it is not set. */
export function propNote(prop: PreviewProp): string {
  if (prop.set) return '';
  return prop.value === null || prop.value === undefined ? ', not set' : `, default ${JSON.stringify(prop.value)}`;
}

/** The value a text field sends, as the plugin's form reads it (empty on a prop the element leaves out: not set). */
export function valueOf(prop: PreviewProp, text: string): unknown {
  if (text === '' && !prop.set) return null;
  if (prop.type === 'number') {
    const n = Number(text);
    return text.trim() !== '' && Number.isFinite(n) ? n : text;
  }
  if (prop.type === 'object' || prop.type === 'array') {
    try {
      return JSON.parse(text);
    } catch {
      return text;
    }
  }
  return text;
}

export function comparisonText(r: PreviewComparison): string {
  if (r.problem) return r.problem;
  if (r.baselineMissing) return 'no baseline picture';
  if (r.changed) return `changed: ${(r.changedShare * 100).toFixed(2)}% of pixels`;
  return 'unchanged';
}
