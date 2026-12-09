// The text of one Dockside terminal (Metro or Build) since its process started, kept so a terminal the developer
// closed shows it again when reopened (docs/vscode/run-debug/run.md, "Build and Metro output").

/** Terminals need CRLF: a lone LF moves down without going back to the first column. */
export function toTerminal(text: string, previousEndedWithCr = false): string {
  let out = '';
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    const before = i === 0 ? (previousEndedWithCr ? '\r' : '') : text[i - 1];
    out += c === '\n' && before !== '\r' ? '\r\n' : c;
  }
  return out;
}

export const DIM = '\x1b[2m';
export const RESET = '\x1b[0m';
/** Clears the screen and the scrollback, and puts the cursor home. */
export const CLEAR = '\x1b[2J\x1b[3J\x1b[H';

export class OutputBuffer {
  private chunks: string[] = [];
  private size = 0;
  private endsWithCr = false;

  constructor(private readonly limit = 1024 * 1024) {}

  /** Starts over; returns what to write to an open terminal. */
  reset(header: string): string {
    this.chunks = [];
    this.size = 0;
    this.endsWithCr = false;
    return CLEAR + this.append(header);
  }

  /** Keeps [text] (converted for the terminal) and returns it, to write to an open terminal. */
  append(text: string): string {
    const converted = toTerminal(text, this.endsWithCr);
    if (text.length) this.endsWithCr = text.endsWith('\r');
    this.chunks.push(converted);
    this.size += converted.length;
    while (this.size > this.limit && this.chunks.length > 1) this.size -= this.chunks.shift()!.length;
    return converted;
  }

  /** Everything kept, for a terminal that opens now. */
  text(): string {
    return this.chunks.join('');
  }
}
