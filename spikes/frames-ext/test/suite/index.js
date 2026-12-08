// Runs inside the test VS Code: drives spikeFrames.run for every surface x transport x size and asserts.
const vscode = require('vscode');
const fs = require('fs');
const path = require('path');
const assert = require('assert');

exports.run = async function () {
  const durationMs = +process.env.DURATION_MS || 10000;
  await vscode.extensions.getExtension('dockside-spikes.spike-frames').activate();
  const cases = [];
  // Negative control first: without the port in connect-src the socket must be blocked.
  cases.push({ surface: 'panel', transport: 'ws', csp: 'none', width: 603, height: 1311, durationMs: 3000 });
  for (const [width, height] of [[1206, 2622], [603, 1311]])
    for (const surface of ['panel', 'view'])
      for (const transport of ['ws', 'postMessage']) cases.push({ surface, transport, width, height, durationMs });
  if (process.env.SIM_UDID) {
    const simHelper = process.env.SIM_HELPER || path.resolve(__dirname, '../../../../sim-helper/.build/release/dockside-sim-helper');
    for (const surface of ['panel', 'view'])
      for (const transport of ['ws', 'postMessage']) cases.push({ surface, transport, source: 'sim-helper', simHelper, udid: process.env.SIM_UDID, durationMs });
  }
  if (process.env.FRAMES_DIR) {
    for (const surface of ['panel', 'view'])
      for (const transport of ['ws', 'postMessage']) cases.push({ surface, transport, source: 'files', dir: process.env.FRAMES_DIR, durationMs });
  }
  const results = [];
  for (const c of cases) {
    const r = await vscode.commands.executeCommand('spikeFrames.run', c);
    console.log('SPIKE-A ' + JSON.stringify(r));
    results.push(r);
  }
  const outDir = path.resolve(__dirname, '../../../logs');
  fs.mkdirSync(outDir, { recursive: true });
  fs.writeFileSync(path.join(outDir, 'frames-results.json'), JSON.stringify(results, null, 2));
  // Table for RESULTS.md
  console.log('\n| source | size | surface | transport | recv fps | drawn fps | decode ms avg/p95 | send→draw ms p50/p95 | Mbit/s | ext host CPU % | Origin |');
  console.log('|---|---|---|---|---|---|---|---|---|---|---|');
  for (const r of results) console.log(`| ${r.source}${r.csp === 'none' ? ' (CSP none)' : ''} | ${r.size} | ${r.surface} | ${r.transport} | ${r.receivedFps} | ${r.drawnFps} | ${r.decodeMsAvg}/${r.decodeMsP95} | ${r.sendToDrawMsP50}/${r.sendToDrawMsP95} | ${r.mbitPerSec} | ${r.extHostCpuPct} | ${(r.handshakes[0] || {}).origin} |`);

  const neg = results[0];
  assert.ok(neg.received === undefined || neg.receivedFps === 0, 'CSP none must block the socket');
  for (const r of results.slice(1)) {
    assert.ok(!r.error, r.error);
    assert.ok(r.drawnFps > 0, `no frames drawn for ${r.surface}/${r.transport}/${r.size}`);
  }
};
