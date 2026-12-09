// Process output with ANSI escape codes as styled lines, for the Metro, Build and Native Logs tabs
// (the plugin shows them in IntelliJ consoles, which read the same codes). Colours come from VS Code's terminal
// theme. Handles what bundlers and build tools write: SGR styles (16, 256 and RGB colours), CR to redraw a
// progress line, erase line, and clear screen. Other sequences are dropped.

export interface Style {
  fg?: string;
  bg?: string;
  bold?: boolean;
  dim?: boolean;
  italic?: boolean;
  underline?: boolean;
}

export interface Span {
  text: string;
  style: Style;
}

/** A line is replaced, not changed, when more text comes, so a view can skip lines it already drew. */
export type Line = readonly Span[];

const NAMES = ['Black', 'Red', 'Green', 'Yellow', 'Blue', 'Magenta', 'Cyan', 'White'];

/** The theme's colour for ANSI colour [n] (0–15). */
export function themeColor(n: number): string {
  return `var(--vscode-terminal-ansi${n >= 8 ? 'Bright' : ''}${NAMES[n % 8]})`;
}

/** xterm's 256-colour palette: 16 theme colours, a 6×6×6 cube, then 24 greys. */
export function color256(n: number): string {
  if (n < 16) return themeColor(n);
  if (n < 232) {
    const c = n - 16;
    const level = (v: number) => (v === 0 ? 0 : 55 + v * 40);
    return `rgb(${level(Math.floor(c / 36))}, ${level(Math.floor(c / 6) % 6)}, ${level(c % 6)})`;
  }
  const grey = 8 + (n - 232) * 10;
  return `rgb(${grey}, ${grey}, ${grey})`;
}

export class AnsiText {
  private done: Line[] = [];
  private current: Span[] = [];
  private style: Style = {};
  /** A CR not yet followed by anything: an LF after it is a line end, other text redraws the line. */
  private carriageReturn = false;
  /** An escape sequence cut between two pieces of output. */
  private partial = '';

  constructor(private readonly maxLines = 10_000) {}

  /** The finished lines, then the line being written (when it has text). */
  lines(): Line[] {
    return this.current.length ? [...this.done, this.current.slice()] : this.done.slice();
  }

  clear(): void {
    this.done = [];
    this.current = [];
    this.carriageReturn = false;
  }

  write(input: string): void {
    let text = this.partial + input;
    this.partial = '';
    let plain = '';
    const flush = () => {
      if (plain) this.add(plain);
      plain = '';
    };
    for (let i = 0; i < text.length; i++) {
      const c = text[i];
      if (c === '\x1b') {
        flush();
        const end = this.escape(text, i);
        if (end < 0) {
          this.partial = text.slice(i);
          return;
        }
        i = end;
      } else if (c === '\n') {
        flush();
        this.carriageReturn = false;
        this.newLine();
      } else if (c === '\r') {
        flush();
        this.carriageReturn = true;
      } else if (c === '\b' || c === '\x07' || (c < ' ' && c !== '\t')) {
        // Bell, backspace and other controls: dropped.
      } else {
        if (this.carriageReturn) {
          this.current = [];
          this.carriageReturn = false;
        }
        plain += c;
      }
    }
    flush();
    text = '';
  }

  /** Handles the sequence at [start]; returns its last index, or -1 when it is cut off. */
  private escape(text: string, start: number): number {
    const kind = text[start + 1];
    if (kind === undefined) return -1;
    if (kind === '[') {
      let i = start + 2;
      while (i < text.length && !(text.charCodeAt(i) >= 0x40 && text.charCodeAt(i) <= 0x7e)) i++;
      if (i >= text.length) return -1;
      this.csi(text.slice(start + 2, i), text[i]);
      return i;
    }
    if (kind === ']') {
      // OSC (titles, hyperlinks): up to BEL or ESC \.
      for (let i = start + 2; i < text.length; i++) {
        if (text[i] === '\x07') return i;
        if (text[i] === '\x1b' && text[i + 1] === '\\') return i + 1;
      }
      return -1;
    }
    return start + 1;
  }

  private csi(params: string, final: string): void {
    if (final === 'm') return this.sgr(params);
    if (final === 'J' && (params === '2' || params === '3')) return this.clear();
    if (final === 'K') {
      // Erase the line: what follows redraws it.
      this.current = [];
      this.carriageReturn = false;
    }
  }

  private sgr(params: string): void {
    const codes = params === '' ? [0] : params.split(';').map((p) => Number(p) || 0);
    const s: Style = { ...this.style };
    for (let i = 0; i < codes.length; i++) {
      const c = codes[i];
      if (c === 0) Object.keys(s).forEach((k) => delete s[k as keyof Style]);
      else if (c === 1) s.bold = true;
      else if (c === 2) s.dim = true;
      else if (c === 3) s.italic = true;
      else if (c === 4) s.underline = true;
      else if (c === 22) s.bold = s.dim = undefined;
      else if (c === 23) s.italic = undefined;
      else if (c === 24) s.underline = undefined;
      else if (c >= 30 && c <= 37) s.fg = themeColor(c - 30);
      else if (c >= 90 && c <= 97) s.fg = themeColor(c - 90 + 8);
      else if (c === 39) s.fg = undefined;
      else if (c >= 40 && c <= 47) s.bg = themeColor(c - 40);
      else if (c >= 100 && c <= 107) s.bg = themeColor(c - 100 + 8);
      else if (c === 49) s.bg = undefined;
      else if (c === 38 || c === 48) {
        const key = c === 38 ? 'fg' : 'bg';
        if (codes[i + 1] === 5 && i + 2 < codes.length) {
          s[key] = color256(codes[i + 2]);
          i += 2;
        } else if (codes[i + 1] === 2 && i + 4 < codes.length) {
          s[key] = `rgb(${codes[i + 2]}, ${codes[i + 3]}, ${codes[i + 4]})`;
          i += 4;
        }
      }
    }
    for (const k of Object.keys(s) as (keyof Style)[]) if (s[k] === undefined) delete s[k];
    this.style = s;
  }

  private add(text: string): void {
    const last = this.current[this.current.length - 1];
    if (last && sameStyle(last.style, this.style)) this.current[this.current.length - 1] = { text: last.text + text, style: last.style };
    else this.current.push({ text, style: this.style });
  }

  private newLine(): void {
    this.done.push(this.current);
    this.current = [];
    if (this.done.length > this.maxLines) this.done.splice(0, this.done.length - this.maxLines);
  }
}

function sameStyle(a: Style, b: Style): boolean {
  return a.fg === b.fg && a.bg === b.bg && !!a.bold === !!b.bold && !!a.dim === !!b.dim && !!a.italic === !!b.italic && !!a.underline === !!b.underline;
}
