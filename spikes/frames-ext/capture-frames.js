// Captures N distinct real frames from dockside-sim-helper into a folder (for the 'files' source).
// Usage: node frames-ext/capture-frames.js <udid> <outDir> [count] ; move the simulator screen while it runs.
const fs = require('fs'), path = require('path');
const { simHelperSource } = require('./frames');
const [udid, outDir, count = '8'] = process.argv.slice(2);
const bin = path.resolve(__dirname, '../../sim-helper/.build/release/dockside-sim-helper');
fs.mkdirSync(outDir, { recursive: true });
let n = 0;
const child = simHelperSource(bin, udid, (w, h, jpeg) => {
  fs.writeFileSync(path.join(outDir, `f${String(n).padStart(2, '0')}.jpg`), jpeg);
  fs.writeFileSync(path.join(outDir, 'meta.json'), JSON.stringify({ width: w, height: h }));
  console.log(`frame ${n} ${w}x${h} ${jpeg.length} bytes`);
  if (++n >= +count) { child.kill(); process.exit(0); }
}, (l) => console.error(l));
setTimeout(() => { child.kill(); process.exit(n ? 0 : 1); }, 60000);
