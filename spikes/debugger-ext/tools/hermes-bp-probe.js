// Direct CDP probe (no js-debug): how does Hermes answer setBreakpointByUrl for a line in the dev bundle, and does
// it pause? Usage: node hermes-bp-probe.js <metroPort> <udid> <line0> <col0> [deepLink]
const { WebSocket } = require('ws');
const { execFile } = require('child_process');
const { pickTarget } = require('../cdp-proxy');
const [metroPort, udid, line, col, link = 'expoapp://shop/7'] = process.argv.slice(2);
(async () => {
  const t = await pickTarget(+metroPort);
  const u = new URL(t.webSocketDebuggerUrl);
  const ws = new WebSocket(t.webSocketDebuggerUrl, { headers: { Origin: `http://${u.host}` }, maxPayload: 1 << 30 });
  let id = 0; const pend = new Map();
  const send = (method, params = {}) => new Promise((r) => { const i = ++id; pend.set(i, r); ws.send(JSON.stringify({ id: i, method, params })); });
  let bundle;
  ws.on('message', async (raw) => {
    const m = JSON.parse(String(raw));
    if (m.id && pend.has(m.id)) { pend.get(m.id)(m); pend.delete(m.id); return; }
    if (m.method === 'Debugger.scriptParsed' && /entry\.bundle/.test(m.params.url)) bundle = m.params.url;
    if (m.method === 'Debugger.breakpointResolved') console.log('breakpointResolved', JSON.stringify(m.params));
    if (m.method === 'Debugger.paused') {
      const f = m.params.callFrames[0];
      console.log('PAUSED reason=%s hit=%j fn=%s loc=%j url=%j', m.params.reason, m.params.hitBreakpoints, f.functionName, f.location, f.url);
      await send('Debugger.resume'); ws.close(); process.exit(0);
    }
  });
  await new Promise((r) => ws.on('open', r));
  await send('Runtime.enable');
  console.log('Debugger.enable', JSON.stringify((await send('Debugger.enable')).result));
  await new Promise((r) => setTimeout(r, 1500));
  console.log('bundle url', bundle && bundle.slice(0, 90));
  for (const [l, c] of [[+line, +col], [+line, 0], [+line + 2, 0]]) {
    const r = await send('Debugger.setBreakpointByUrl', { url: bundle, lineNumber: l, columnNumber: c });
    console.log(`setBreakpointByUrl line=${l} col=${c} ->`, JSON.stringify(r.result || r.error));
  }
  execFile('xcrun', ['simctl', 'openurl', udid, link], () => {});
  setTimeout(() => { console.log('no pause within 15 s'); process.exit(1); }, 15000);
})();
