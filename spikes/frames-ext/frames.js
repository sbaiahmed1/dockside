// Frame source shared by the extension: synthetic JPEGs (pre-encoded with jpeg-js) or sim-helper output.
const jpeg = require('jpeg-js');
const { spawn } = require('child_process');

/** Synthetic "app screen": flat bars, a gradient header and some text-like noise, so the JPEG is about as
 * compressible as a real UI screenshot (mostly flat colour) rather than pure noise. */
function syntheticFrame(width, height, seed) {
  const data = Buffer.alloc(width * height * 4);
  let r = seed * 7919;
  const rnd = () => ((r = (r * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff);
  for (let y = 0; y < height; y++) {
    const band = Math.floor((y / height) * 12);
    for (let x = 0; x < width; x++) {
      const i = (y * width + x) * 4;
      let c;
      if (y < height * 0.12) c = [30 + (x * 200) / width, 90 + seed * 30, 200 - (y * 100) / height];
      else if (band % 2 === 0) c = [245, 245, 247];
      else c = [255, 255, 255];
      // "text rows": short dark dashes on some lines
      const row = Math.floor(y / 24);
      if (y >= height * 0.12 && (y % 24) > 6 && (y % 24) < 18 && ((row + seed) % 3 !== 0)) {
        const col = Math.floor(x / 14);
        if (x > 40 && x < width * (0.5 + 0.4 * (((row * 31 + seed) % 7) / 7)) && ((col * 13 + row + seed) % 5) !== 0) c = [40, 40, 45];
      }
      // a moving square, so consecutive frames differ
      const sx = (seed * 97) % (width - 200), sy = height * 0.4 + ((seed * 53) % 300);
      if (x > sx && x < sx + 200 && y > sy && y < sy + 200) c = [220, 60 + rnd() * 30, 80];
      data[i] = c[0]; data[i + 1] = c[1]; data[i + 2] = c[2]; data[i + 3] = 255;
    }
  }
  return jpeg.encode({ data, width, height }, 75).data; // sim-helper default quality is 0.75
}

const cache = new Map();
function syntheticSet(width, height, count = 6) {
  const key = `${width}x${height}`;
  if (!cache.has(key)) {
    const t0 = Date.now();
    const frames = [];
    for (let s = 0; s < count; s++) frames.push(syntheticFrame(width, height, s + 1));
    cache.set(key, { frames, encodeMs: (Date.now() - t0) / count });
  }
  return cache.get(key);
}

/** Header (24 bytes) then JPEG: [ver u8][rot u8][res u16][seq u32][w u32][h u32][sentAt f64 ms epoch]. */
function packFrame(seq, width, height, jpegBuf) {
  const out = Buffer.allocUnsafe(24 + jpegBuf.length);
  out.writeUInt8(1, 0); out.writeUInt8(0, 1); out.writeUInt16BE(0, 2);
  out.writeUInt32BE(seq >>> 0, 4); out.writeUInt32BE(width, 8); out.writeUInt32BE(height, 12);
  out.writeDoubleBE(Date.now(), 16);
  jpegBuf.copy(out, 24);
  return out;
}

/** Real frames: runs dockside-sim-helper --udid and parses its stdout ([type u8][len u32 BE][payload]). */
function simHelperSource(binary, udid, onFrame, log) {
  const child = spawn(binary, ['--udid', udid], { stdio: ['pipe', 'pipe', 'pipe'] });
  let buf = Buffer.alloc(0);
  child.stdout.on('data', (chunk) => {
    buf = Buffer.concat([buf, chunk]);
    while (buf.length >= 5) {
      const len = buf.readUInt32BE(1);
      if (buf.length < 5 + len) break;
      const type = buf[0];
      const payload = buf.subarray(5, 5 + len);
      buf = buf.subarray(5 + len);
      if (type === 1) onFrame(payload.readUInt32BE(0), payload.readUInt32BE(4), Buffer.from(payload.subarray(8)));
    }
  });
  child.stderr.on('data', (d) => log(String(d).trim()));
  return child;
}

/** Real JPEGs captured from dockside-sim-helper (capture-frames.js), replayed in a loop. */
function filesSet(dir) {
  const fs = require('fs'), path = require('path');
  const names = fs.readdirSync(dir).filter((n) => n.endsWith('.jpg')).sort();
  const meta = JSON.parse(fs.readFileSync(path.join(dir, 'meta.json'), 'utf8'));
  return { frames: names.map((n) => fs.readFileSync(path.join(dir, n))), width: meta.width, height: meta.height, encodeMs: 0 };
}

module.exports = { filesSet, syntheticSet, packFrame, simHelperSource };
