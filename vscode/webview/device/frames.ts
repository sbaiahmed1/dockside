// The frame socket's client (docs/vscode/foundations/daemon-protocol.md, "Frame socket"): binary messages of a
// 20-byte header and a JPEG, decoded with createImageBitmap, newest frame wins. Input goes back as text messages.

export interface DecodedFrame {
  bitmap: ImageBitmap;
  /** Clockwise quarter turns to apply when drawing. */
  rotation: number;
  seq: number;
  width: number;
  height: number;
}

export const HEADER_SIZE = 20;

export interface FrameHeader {
  version: number;
  rotation: number;
  seq: number;
  width: number;
  height: number;
  ms: number;
}

export function readHeader(data: ArrayBuffer): FrameHeader {
  const v = new DataView(data);
  return { version: v.getUint8(0), rotation: v.getUint8(1) & 3, seq: v.getUint32(4), width: v.getUint32(8), height: v.getUint32(12), ms: v.getUint32(16) };
}

export class FrameSocket {
  private socket?: WebSocket;
  private pending?: ArrayBuffer;
  private decoding = false;
  private closed = false;
  private retry = 500;

  constructor(
    private readonly url: string,
    private readonly onFrame: (frame: DecodedFrame) => void,
    private readonly onOpen: () => void,
  ) {
    this.connect();
  }

  send(message: object): void {
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify(message));
  }

  close(): void {
    this.closed = true;
    this.socket?.close();
  }

  private connect(): void {
    const socket = new WebSocket(this.url);
    socket.binaryType = 'arraybuffer';
    socket.onopen = () => {
      this.retry = 500;
      this.onOpen();
    };
    socket.onmessage = (e) => {
      if (!(e.data instanceof ArrayBuffer) || e.data.byteLength <= HEADER_SIZE) return;
      this.pending = e.data;
      void this.pump();
    };
    // The daemon restarting replaces the whole page; this covers short drops.
    socket.onclose = () => {
      if (this.closed) return;
      setTimeout(() => this.connect(), this.retry);
      this.retry = Math.min(this.retry * 2, 5000);
    };
    this.socket = socket;
  }

  private async pump(): Promise<void> {
    if (this.decoding || !this.pending) return;
    this.decoding = true;
    const data = this.pending;
    this.pending = undefined;
    try {
      const h = readHeader(data);
      if (h.version === 1) {
        const bitmap = await createImageBitmap(new Blob([new Uint8Array(data, HEADER_SIZE)], { type: 'image/jpeg' }));
        this.onFrame({ bitmap, rotation: h.rotation, seq: h.seq, width: h.width, height: h.height });
      }
    } catch (e) {
      console.warn('[dockside] could not decode a frame', e);
    } finally {
      this.decoding = false;
      void this.pump();
    }
  }
}
