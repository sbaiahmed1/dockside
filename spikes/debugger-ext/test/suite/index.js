// Runs inside the test VS Code (workspace: examples/expo-app). For each case: start the CDP logging proxy, set a
// breakpoint in src/app/shop/[id].tsx, attach js-debug through the proxy, open expoapp://shop/<n> on the
// simulator so ProductScreen renders, wait for DAP 'stopped', read the stack and record where it maps.
const vscode = require('vscode');
const fs = require('fs');
const path = require('path');
const { execFile } = require('child_process');
const { startProxy } = require('../../cdp-proxy');

const LOGS = path.resolve(__dirname, '../../../logs');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const ALL_CASES = {
  'raw-chrome': { mode: 'raw', type: 'chrome' },
  'dockside-chrome': { mode: 'dockside', type: 'chrome' },
  'dockside-pwa-chrome': { mode: 'dockside', type: 'pwa-chrome' },
  'dockside-node': { mode: 'dockside', type: 'node' },
  'raw-node-override': { mode: 'raw', type: 'node', extra: { sourceMapPathOverrides: { '/[metro-project]/*': '${workspaceFolder}/*' } } },
  'dockside-node-skipnm': { mode: 'dockside', type: 'node', extra: { skipFiles: ['**/node_modules/**'] } },
  'dockside-node-noproxyfix': { mode: 'dockside-maps-only', type: 'node' },
  'raw-chrome-versionws': { mode: 'raw', type: 'chrome', versionWs: true },
  'dockside-chrome-versionws': { mode: 'dockside', type: 'chrome', versionWs: true },
  'raw-node': { mode: 'raw', type: 'node' },
};

let current = null; // per-case DAP recorder
vscode.debug.registerDebugAdapterTrackerFactory('*', {
  createDebugAdapterTracker(session) {
    return {
      onWillReceiveMessage: (m) => current?.record('editor>', session, m),
      onDidSendMessage: (m) => current?.record('<adapter', session, m),
      onError: (e) => current?.record('error', session, { error: String(e) }),
      onExit: (code, signal) => current?.record('exit', session, { code, signal }),
    };
  },
});

function recorder(name) {
  const file = fs.createWriteStream(path.join(LOGS, `dap-${name}.jsonl`), { flags: 'w' });
  const r = {
    stopped: [], breakpointStates: [], outputs: [], sessions: new Map(),
    waiters: [],
    record(dir, session, m) {
      r.sessions.set(session.id, session);
      const s = JSON.stringify(m);
      file.write(JSON.stringify({ t: Date.now(), dir, session: session.type + ':' + session.name, m: s.length > 2000 ? s.slice(0, 2000) + '…' : m }) + '\n');
      if (m.type === 'event' && m.event === 'stopped') { r.stopped.push({ session, body: m.body }); r.waiters.splice(0).forEach((w) => w()); }
      if (m.type === 'response' && m.command === 'setBreakpoints') r.breakpointStates.push({ via: 'setBreakpoints', bps: m.body?.breakpoints });
      if (m.type === 'event' && m.event === 'breakpoint') r.breakpointStates.push({ via: 'event', reason: m.body.reason, bp: m.body.breakpoint });
      if (m.type === 'event' && m.event === 'output' && m.body.category !== 'stdout' && m.body.category !== 'console') r.outputs.push(m.body.output.trim().slice(0, 300));
    },
    waitStopped(ms) {
      if (r.stopped.length) return Promise.resolve(true);
      return new Promise((res) => { const t = setTimeout(() => res(false), ms); r.waiters.push(() => { clearTimeout(t); res(true); }); });
    },
    close: () => file.end(),
  };
  return r;
}

const openUrl = (udid, url) => new Promise((res) => execFile('xcrun', ['simctl', 'openurl', udid, url], (err) => res(err ? String(err) : 'ok')));

async function runCase(name, c, appRoot, udid, metroPort) {
  const result = { case: name, ...c };
  const proxy = await startProxy({ metroPort, mode: c.mode, versionWs: !!c.versionWs, logFile: path.join(LOGS, `cdp-${name}.jsonl`) });
  current = recorder(name);
  const config = {
    type: c.type,
    request: 'attach',
    name: `spike ${name}`,
    // js-debug 1.140 honours websocketAddress only for node attach; chrome attach discovers the target
    // through http://address:port/json/version and /json/list (checked in the bundled extension.js).
    ...(c.type === 'node' ? { websocketAddress: proxy.webSocketUrl } : { address: '127.0.0.1', port: proxy.port }),
    sourceMaps: true,
    resolveSourceMapLocations: null,
    // No node_modules skipFiles by default: Expo serves the app from /node_modules/expo-router/entry.bundle, so
    // the pattern matches the bundle URL and js-debug marks every app source "Skipped by skipFiles".
    skipFiles: [],
    enableContentValidation: false,
    timeout: 20000,
    ...(c.type === 'node' ? { cwd: appRoot } : { webRoot: appRoot }),
    ...(c.extra || {}),
  };
  result.config = { ...config, ...(config.websocketAddress ? { websocketAddress: 'ws://127.0.0.1:<proxy>/devtools/page/dockside-app' } : { port: '<proxy>' }) };
  const t0 = Date.now();
  let session;
  const started = new Promise((res) => {
    const d = vscode.debug.onDidStartDebugSession((s) => { if (s.name === config.name || s.configuration.name === config.name) { session = s; d.dispose(); res(); } });
  });
  let ok;
  try { ok = await Promise.race([vscode.debug.startDebugging(vscode.workspace.workspaceFolders[0], config), sleep(45000).then(() => 'timeout')]); } catch (e) { ok = false; result.startError = String(e).slice(0, 500); }
  result.startDebuggingReturned = ok;
  if (ok === 'timeout') { result.startTimedOut = true; await vscode.debug.stopDebugging(); ok = false; }
  if (!ok) {
    await sleep(1000);
    result.adapterNonConsoleOutput = current.outputs.slice(0, 15);
    result.cdp = { commands: proxy.summary.commands, errors: proxy.summary.errors, http: proxy.summary.http };
    current.close(); current = null; proxy.close(); return result;
  }
  await Promise.race([started, sleep(5000)]);
  // js-debug's top-level session for chrome/node attach spawns a child session that does the real work.
  await sleep(12000); // scripts + source maps of the dev bundle
  result.secondsToSettle = (Date.now() - t0) / 1000;
  const sessions = [];
  try {
    const all = [...current.sessions];
    result.sessionCount = all.length;
  } catch {}
  // Loaded sources (does the .tsx resolve to a file on disk?)
  try {
    const active = [...current.sessions.values()].at(-1);
    const ls = await active.customRequest('loadedSources');
    const paths = (ls.sources || []).map((s) => s.path || s.name);
    result.loadedSourcesCount = paths.length;
    result.loadedProductScreen = paths.filter((p) => p && p.includes('shop/[id].tsx')).slice(0, 3);
    result.loadedSampleSrc = paths.filter((p) => p && p.includes('/src/')).slice(0, 5);
  } catch (e) { result.loadedSourcesError = String(e); }

  for (let attempt = 0; attempt < 3 && !current.stopped.length; attempt++) {
    const id = 1 + Math.floor(Math.random() * 20);
    result.openUrl = await openUrl(udid, `expoapp://shop/${id}`);
    await current.waitStopped(15000);
  }
  result.breakpointStates = current.breakpointStates.slice(-4);
  if (current.stopped.length) {
    const { session: s, body } = current.stopped[0];
    result.stoppedReason = body.reason;
    result.stoppedDescription = body.description;
    try {
      const st = await s.customRequest('stackTrace', { threadId: body.threadId, startFrame: 0, levels: 5 });
      result.topFrames = st.stackFrames.map((f) => ({ name: f.name, path: f.source?.path ?? f.source?.name, line: f.line, column: f.column, origin: f.source?.origin, hint: f.presentationHint }));
      const scopes = await s.customRequest('scopes', { frameId: st.stackFrames[0].id });
      result.scopes = scopes.scopes.map((x) => x.name);
      const ev = await s.customRequest('evaluate', { expression: 'typeof id', frameId: st.stackFrames[0].id, context: 'watch' }).catch((e) => ({ result: 'ERR ' + e }));
      result.evaluateTypeofId = ev.result;
    } catch (e) { result.stackError = String(e); }
    try { await s.customRequest('continue', { threadId: body.threadId }); } catch {}
  }
  result.adapterNonConsoleOutput = current.outputs.slice(0, 15);
  await vscode.debug.stopDebugging();
  await sleep(1500);
  result.cdp = { commands: proxy.summary.commands, errors: proxy.summary.errors, swallowed: proxy.summary.swallowed, rewritten: proxy.summary.rewritten.slice(0, 10), http: proxy.summary.http, target: proxy.summary.target };
  current.close(); current = null;
  proxy.close();
  return result;
}

exports.run = async function () {
  fs.mkdirSync(LOGS, { recursive: true });
  const appRoot = vscode.workspace.workspaceFolders[0].uri.fsPath;
  const udid = process.env.SIM_UDID;
  const metroPort = +process.env.METRO_PORT;
  const names = process.env.CASES ? process.env.CASES.split(',') : Object.keys(ALL_CASES);
  const file = path.join(appRoot, 'src/app/shop/[id].tsx');
  // Line 12 (`const { id } = useLocalSearchParams()`) compiles to a multi-line `var {\n id\n } = ...`, line 13
  // (`const theme = useTheme()`) to a single line. Both are set; which one binds is part of the result.
  vscode.debug.addBreakpoints([11, 12].map((l) => new vscode.SourceBreakpoint(new vscode.Location(vscode.Uri.file(file), new vscode.Position(l, 0)))));
  const results = [];
  for (const name of names) {
    const r = await runCase(name, ALL_CASES[name], appRoot, udid, metroPort);
    console.log('SPIKE-B ' + JSON.stringify(r));
    results.push(r);
    fs.writeFileSync(path.join(LOGS, 'debugger-results.json'), JSON.stringify(results, null, 2));
  }
  vscode.debug.removeBreakpoints(vscode.debug.breakpoints);
};
