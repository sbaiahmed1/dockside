// Runs inside the test VS Code. A small runner: each check prints ✓ or ✗, and any failure fails the run.
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vscode = require('vscode');

const ID = 'sbaiahmed1.dockside-rn';

async function waitFor(what, read, timeoutMs = 60000) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const value = await read();
    if (value) return value;
    if (Date.now() > end) throw new Error(`Timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 200));
  }
}

/** An MP4's duration in seconds, from its movie header (`mvhd`). */
function mp4Seconds(bytes) {
  const at = bytes.indexOf('mvhd');
  assert.ok(at > 0, 'not an MP4');
  const v1 = bytes[at + 4] === 1;
  const timescale = bytes.readUInt32BE(at + (v1 ? 24 : 16));
  const duration = v1 ? Number(bytes.readBigUInt64BE(at + 28)) : bytes.readUInt32BE(at + 20);
  return duration / timescale;
}

/** A JPEG's size, from its first start-of-frame marker. */
function jpegSize(bytes) {
  for (let i = 2; i < bytes.length - 9;) {
    if (bytes[i] !== 0xff) { i++; continue; }
    const marker = bytes[i + 1];
    if (marker >= 0xc0 && marker <= 0xc3) return { height: bytes.readUInt16BE(i + 5), width: bytes.readUInt16BE(i + 7) };
    i += 2 + bytes.readUInt16BE(i + 2);
  }
  throw new Error('not a JPEG');
}

function alive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

exports.run = async function () {
  const checks = [];
  const check = (name, f) => checks.push([name, f]);
  const extension = vscode.extensions.getExtension(ID);
  let api;
  let daemon;

  check('activates on the example app and finds it', async () => {
    api = await extension.activate();
    assert.ok(api.app, 'no app found');
    assert.strictEqual(path.basename(api.app.root), 'expo-app');
    assert.strictEqual(api.app.kind, 'expo');
  });

  check('starts the daemon and gets its hello', async () => {
    daemon = await waitFor('the daemon', () => api.daemon());
    const state = await waitFor('a running daemon', () => (daemon.state.kind === 'running' ? daemon.state : daemon.state.kind === 'failed' ? assert.fail(daemon.state.message) : undefined), 90000);
    assert.strictEqual(state.hello.protocol, 1);
    assert.ok(state.hello.frames && state.hello.frames.port > 0 && state.hello.frames.key, 'no frame socket');
    console.log(`      daemon ${state.hello.daemonVersion}, pid ${state.pid}, capabilities ${state.hello.capabilities.join(', ')}`);
  });

  check('registers every contributed command', async () => {
    const all = new Set(await vscode.commands.getCommands(true));
    const contributed = extension.packageJSON.contributes.commands.map((c) => c.command);
    assert.deepStrictEqual(contributed.filter((c) => !all.has(c)), []);
  });

  check('lists devices through the daemon', async () => {
    const list = await daemon.connection.request('device.list', {});
    assert.ok(Array.isArray(list.devices));
    console.log(`      ${list.devices.length} devices; problems: ${list.problems.join('; ') || 'none'}`);
    const state = await daemon.connection.request('device.getState', {});
    assert.ok(typeof state === 'object');
  });

  // The panel is a view in the Secondary Side Bar, docked on the right as the JetBrains tool window is: never an
  // editor tab.
  const editorPanels = () => vscode.window.tabGroups.all.flatMap((g) => g.tabs)
    .filter((t) => t.input instanceof vscode.TabInputWebview && t.input.viewType.endsWith('dockside.panel'));
  check('docks the Dockside panel in the right side bar, in front the first time', async () => {
    // The first activation in a workspace shows it.
    await waitFor('the panel in front', () => api.panel().visible, 10000);
    await vscode.commands.executeCommand('dockside.showDevice');
    await vscode.commands.executeCommand('dockside.showMetroOutput');
    assert.ok(api.panel().visible);
    assert.strictEqual(editorPanels().length, 0, 'the panel opened as an editor tab');
  });

  // Run App itself is not run here: it would relaunch (and maybe rebuild) the app on a simulator in use.
  check('reports the run state, and Reload without a bundler is not delivered', async () => {
    const state = await daemon.connection.request('run.getState', {});
    assert.strictEqual(state.run.state, 'idle');
    assert.strictEqual(state.metro.state, 'stopped');
    assert.deepStrictEqual(state.processes, []);
    assert.deepStrictEqual(await daemon.connection.request('run.reload', {}), { delivered: false });
  });

  check('shows the run output in terminals on request', async () => {
    await vscode.commands.executeCommand('dockside.openOutputInTerminal', 'metro');
    await vscode.commands.executeCommand('dockside.openOutputInTerminal', 'build');
    const names = () => vscode.window.terminals.map((t) => t.name);
    await waitFor('both terminals', () => names().includes('Dockside: Metro') && names().includes('Dockside: Build'), 5000);
  });

  check('opens a log link in the editor, at its line, with the panel still shown', async () => {
    const file = path.join(api.app.root, 'src', 'app', 'index.tsx');
    await vscode.commands.executeCommand('dockside.showDevice');
    await vscode.commands.executeCommand('dockside.openSource', file, 32, 2);
    const editor = await waitFor('the editor', () => vscode.window.visibleTextEditors.find((e) => e.document.uri.fsPath === file), 10000);
    assert.strictEqual(editor.selection.active.line, 31);
    assert.strictEqual(editor.selection.active.character, 2);
    assert.ok(api.panel().visible, 'the panel was hidden');
    assert.strictEqual(editorPanels().length, 0);
  });

  // docs/vscode/run-debug/device.md, "StreamDemand": the panel's frame socket asks for the full rate only while
  // the panel is in front in its side bar.
  check('lowers the stream to 2 fps while the side bar is closed, and back when it is shown', async () => {
    const fullRate = async () => (await daemon.connection.request('device.getState', {})).fullRate;
    await vscode.commands.executeCommand('dockside.showDevice');
    await waitFor('the full rate with the panel shown', fullRate, 10000);
    await vscode.commands.executeCommand('workbench.action.closeAuxiliaryBar');
    await waitFor('the panel hidden', () => !api.panel().visible, 10000);
    try {
      await waitFor('2 fps with the panel hidden', async () => !(await fullRate()), 10000);
    } catch (e) {
      // What the daemon had then (the frame sockets are in its log: "Frame socket …").
      const state = await daemon.connection.request('device.getState', {});
      throw new Error(`${e.message}; device state: ${JSON.stringify(state).slice(0, 600)}`);
    }
    await vscode.commands.executeCommand('dockside.showDevice');
    await waitFor('the full rate again', fullRate, 10000);
    assert.ok(api.panel().visible);
  });

  // docs/vscode/run-debug/router.md, acceptance 1 and 5: the routes come from Expo Router's files before the app runs,
  // and the extension's watch on the folder lists a new file and drops it when it goes.
  check('lists the Expo Router routes from the files, and follows a route file added and removed', async () => {
    const c = daemon.connection;
    const state = await c.request('router.state', {});
    for (const r of ['/', '/explore', '/shop/cart', '/dev-lab', '/a11y-lab', '/tour']) assert.ok(state.routes.includes(r), `${r} is not listed: ${state.routes.join(', ')}`);
    assert.strictEqual(state.routesDir, path.join(api.app.root, 'src', 'app'));
    const changed = [];
    const off = c.on('router/changed', (e) => changed.push(e.routes));
    const file = path.join(state.routesDir, 'tmp-route.tsx');
    try {
      fs.writeFileSync(file, 'export default function TmpRoute() {\n  return null;\n}\n');
      await waitFor('/tmp-route in the list', () => changed.some((r) => r.includes('/tmp-route')), 15000);
      fs.rmSync(file);
      await waitFor('/tmp-route to go', () => changed.length && !changed[changed.length - 1].includes('/tmp-route'), 15000);
    } finally {
      off.dispose();
      fs.rmSync(file, { force: true });
    }
  });

  // docs/vscode/run-debug/flavours.md, acceptance 1, 2 and the remembered choice. The example app has no flavours:
  // two scripts are added to its package.json for the check, and the file is put back after it.
  check('finds flavours when they appear, remembers the choice, and drops them when they go', async () => {
    const file = path.join(api.app.root, 'package.json');
    const original = fs.readFileSync(file, 'utf8');
    const list = () => daemon.connection.request('flavor.list', {});
    const names = (s) => (s.flavors ?? []).map((f) => f.name).sort().join(',');
    try {
      assert.strictEqual(names(await list()), '', 'the example app already has flavours');
      const pkg = JSON.parse(original);
      pkg.scripts = { ...pkg.scripts, 'ios:int': 'APP_ENV=int expo run:ios', 'ios:prd': 'APP_ENV=prd expo run:ios' };
      fs.writeFileSync(file, JSON.stringify(pkg, null, 2) + '\n');
      // flavor.list without refresh returns what was last read: only the file watcher makes it change.
      let state;
      for (const end = Date.now() + 15000; Date.now() < end; await new Promise((r) => setTimeout(r, 300))) {
        state = await list();
        if (names(state) === 'int,prd') break;
      }
      assert.strictEqual(names(state), 'int,prd');
      assert.strictEqual(state.variable, 'APP_ENV');
      assert.ok(state.sources.includes('package.json'), state.sources.join(', '));
      assert.strictEqual((await daemon.connection.request('flavor.select', { name: 'prd' })).selected, 'prd');

      const before = daemon.state.pid;
      await vscode.commands.executeCommand('dockside.restartDaemon');
      const restarted = await waitFor('the restarted daemon', () => (daemon.state.kind === 'running' && daemon.state.pid !== before ? daemon.state : undefined), 90000);
      const after = await restarted.connection.request('flavor.list', { refresh: true });
      assert.strictEqual(after.selected, 'prd', 'the choice did not survive a daemon restart');
    } finally {
      fs.writeFileSync(file, original);
    }
    for (let end = Date.now() + 15000, state; Date.now() < end; await new Promise((r) => setTimeout(r, 300))) {
      state = await list();
      if (names(state) === '') return;
    }
    assert.fail('the flavours were still listed after the scripts were removed');
  });

  // Workspace settings land in the example app's .vscode/settings.json: it is put back as it was after each check.
  const withSettings = async (f) => {
    const file = path.join(api.app.root, '.vscode', 'settings.json');
    const original = fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : undefined;
    try {
      return await f((key, value) => vscode.workspace.getConfiguration('dockside').update(key, value, vscode.ConfigurationTarget.Workspace));
    } finally {
      if (original === undefined) fs.rmSync(file, { force: true });
      else fs.writeFileSync(file, original);
      await waitFor('the settings to be back', async () => (await daemon.connection.request('settings.get', {})).metroPort === 0, 10000).catch(() => undefined);
    }
  };

  check('applies settings without restarting the daemon, and keeps the flavour out of them', async () => {
    const pid = daemon.state.pid;
    const settings = () => daemon.connection.request('settings.get', {});
    await withSettings(async (set) => {
      await set('metro.port', 8090);
      await set('debugger.autoAttach', false);
      await set('metro.env', { DOCKSIDE_CHECK: '1' });
      await waitFor('the daemon to have the new settings', async () => {
        const s = await settings();
        return s.metroPort === 8090 && s.autoAttachDebugger === false && s.metroEnv?.DOCKSIDE_CHECK === '1';
      }, 10000);
      // Back to the defaults: settings.update carries every setting, so a removed one reaches the daemon too.
      await set('metro.port', undefined);
      await set('debugger.autoAttach', undefined);
      await set('metro.env', undefined);
      await waitFor('the daemon to have the defaults again', async () => {
        const s = await settings();
        return s.metroPort === 0 && s.autoAttachDebugger === true && Object.keys(s.metroEnv ?? {}).length === 0;
      }, 10000);
    });
    assert.strictEqual(daemon.state.pid, pid, 'the daemon was restarted');
    const file = path.join(api.app.root, '.vscode', 'settings.json');
    assert.ok(!(fs.existsSync(file) && fs.readFileSync(file, 'utf8').includes('flavor')), 'a flavour was written to settings.json');
  });

  // docs/vscode/ship/new-architecture.md, acceptance 1 and 3 (the scratch file outside the example app).
  check('reports the New Architecture of the example app, and marks old APIs as you type, not in comments', async () => {
    const os = require('node:os');
    const report = await daemon.connection.request('arch.report', {});
    assert.ok(report.config, `no config: ${report.summary}`);
    assert.ok(report.config.reactNative, 'no React Native version');
    assert.strictEqual(report.summary.length, 4);
    assert.ok(report.libraries.length > 0, 'no library with native code');
    assert.ok(report.libraries.every((l) => ['EXPO_MODULE', 'CODEGEN', 'NITRO', 'INTEROP_ONLY'].includes(l.support)));
    // Interop-only first.
    const firstOk = report.libraries.findIndex((l) => l.ok);
    assert.ok(report.libraries.slice(firstOk < 0 ? 0 : firstOk).every((l) => l.ok));

    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-arch-'));
    try {
      const file = path.join(dir, 'Scratch.tsx');
      fs.writeFileSync(file, "import { NativeModules, findNodeHandle } from 'react-native';\n");
      const doc = await vscode.workspace.openTextDocument(file);
      const editor = await vscode.window.showTextDocument(doc);
      await editor.edit((e) => e.insert(new vscode.Position(1, 0), [
        'export function f(ref: any) {',
        "  const s = '🙂'; NativeModules.Foo.bar();",
        '  findNodeHandle(ref);',
        '  ref.current.setNativeProps({});',
        '  // findNodeHandle(ref);',
        '}',
        '',
      ].join('\n')));
      const hints = await waitFor('three hints', () => {
        const found = vscode.languages.getDiagnostics(doc.uri).filter((d) => d.code === 'dockside.legacyArchitecture');
        return found.length === 3 && found;
      }, 20000);
      assert.deepStrictEqual(hints.map((d) => doc.getText(d.range)), ['NativeModules.Foo', 'findNodeHandle', 'setNativeProps']);
      assert.deepStrictEqual(hints.map((d) => d.range.start.line), [2, 3, 4]);
      assert.ok(hints.every((d) => d.message.startsWith('Old architecture: ') && d.severity === vscode.DiagnosticSeverity.Information));
      // A click in the list opens the line at its column.
      const { uses } = await daemon.connection.request('arch.scanText', { path: file, text: doc.getText() });
      await vscode.commands.executeCommand('dockside.openSource', uses[1].file, uses[1].line, uses[1].column);
      const at = vscode.window.activeTextEditor.selection.active;
      assert.deepStrictEqual([at.line, at.character], [3, 2]);
      // Turned off: the hints go.
      await vscode.workspace.getConfiguration().update('dockside.arch.legacyApiHints', false, vscode.ConfigurationTarget.Global);
      await waitFor('no hints', () => vscode.languages.getDiagnostics(doc.uri).every((d) => d.code !== 'dockside.legacyArchitecture'), 10000);
      await vscode.workspace.getConfiguration().update('dockside.arch.legacyApiHints', undefined, vscode.ConfigurationTarget.Global);
      await vscode.commands.executeCommand('workbench.action.revertAndCloseActiveEditor');
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  // docs/vscode/ship/push-and-links.md: presets kept by the daemon; acceptance 1 to 3 are by hand (a running app).
  check('keeps Push & Links presets for the project, starting from the app scheme', async () => {
    const c = daemon.connection;
    const before = await c.request('push.presets', {});
    assert.strictEqual(before.scheme, 'expoapp');
    try {
      const preset = { name: 'Integration explore', kind: 'link', url: 'expoapp://explore' };
      await c.request('push.savePresets', { presets: [...before.presets.filter((p) => p.name !== preset.name), preset] });
      const after = await c.request('push.presets', {});
      assert.deepStrictEqual(after.presets.find((p) => p.name === preset.name)?.url, preset.url);
      await assert.rejects(c.request('push.openLink', { url: 'explore' }), /scheme/);
    } finally {
      await c.request('push.savePresets', { presets: before.presets });
    }
  });

  // docs/vscode/agents/mcp.md: the daemon's endpoint, its instance file for dockside-mcp, and the server VS Code chat gets.

  check('offers Dockside to agents: an instance file naming vscode, and an MCP server for VS Code chat', async () => {
    const fs = require('node:fs');
    const info = await daemon.connection.request('mcp.info', {});
    const instance = JSON.parse(fs.readFileSync(info.instanceFile, 'utf8'));
    assert.strictEqual(instance.ide, 'vscode');
    assert.strictEqual(instance.pid, daemon.state.pid);
    assert.deepStrictEqual(instance.projects.map((p) => p.path), [api.app.root]);
    if (process.platform !== 'win32') assert.strictEqual(fs.statSync(info.instanceFile).mode & 0o777, 0o600);

    const servers = await api.mcpServers();
    assert.strictEqual(servers.length, 1);
    const server = servers[0];
    assert.ok(server instanceof vscode.McpHttpServerDefinition);
    assert.strictEqual(server.uri.toString(), info.url);
    assert.strictEqual(server.headers.Authorization, `Bearer ${info.token}`);
    assert.strictEqual(server.headers['X-Dockside-Project'], api.app.root);
    const response = await fetch(server.uri.toString(), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...server.headers },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list' }),
    });
    assert.strictEqual(response.status, 200);
    const tools = (await response.json()).result.tools.map((t) => t.name);
    assert.ok(tools.includes('rn_screenshot') && tools.includes('rn_more_tools'), tools.join(', '));
    // Seldom needed: rn_more_tools describes it.
    assert.ok(!tools.includes('rn_send_push'), tools.join(', '));
  });

  // docs/vscode/ship/expo-health-upgrade.md, acceptance 2 and 3 (on a throwaway app, never on the example), and the
  // package.json diff of a plan when a newer version exists.

  check('marks project health problems, fixes each one before saving, and leaves the example app clean', async () => {
    const os = require('node:os');
    const issues = (doc) => vscode.commands.executeCommand('dockside.healthIssues', doc.uri);
    const fixFirst = async (doc, title) => {
      const placed = vscode.languages.getDiagnostics(doc.uri).filter((d) => d.source === 'Dockside');
      assert.ok(placed.length, `no diagnostic in ${path.basename(doc.uri.fsPath)}`);
      const actions = await vscode.commands.executeCommand('vscode.executeCodeActionProvider', doc.uri, placed[0].range);
      const action = actions.find((a) => a.title === title);
      assert.ok(action, `no "${title}" in ${actions.map((a) => a.title).join(', ')}`);
      assert.ok(await vscode.workspace.applyEdit(action.edit));
    };
    // The example app: nothing to report.
    for (const name of ['package.json', 'app.json']) {
      const doc = await vscode.workspace.openTextDocument(path.join(api.app.root, name));
      await vscode.window.showTextDocument(doc);
      const r = await daemon.connection.request('health.check', { root: api.app.root, packageJson: name === 'package.json' ? doc.getText() : undefined });
      assert.deepStrictEqual(r.issues, []);
      await new Promise((r) => setTimeout(r, 800));
      assert.deepStrictEqual(vscode.languages.getDiagnostics(doc.uri).filter((d) => d.source === 'Dockside'), []);
    }
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-health-'));
    const write = (file, text) => { fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true }); fs.writeFileSync(path.join(root, file), text); };
    try {
      write('package.json', '{\n  "name": "app",\n  "dependencies": {\n    "expo": "~58.0.26",\n    "expo-video": "~57.0.0",\n    "expo-camera": "~58.0.3"\n  }\n}\n');
      write('app.json', '{\n  "expo": {\n    "name": "app",\n    "plugins": [\n      "expo-router",\n      ["expo-missing-thing", { "x": 1 }]\n    ]\n  }\n}\n');
      write('node_modules/expo/package.json', '{"version":"58.0.26"}');
      write('node_modules/expo/bundledNativeModules.json', '{"expo-video":"~58.0.14","expo-camera":"~58.0.3"}');
      write('node_modules/expo-video/package.json', '{"version":"58.0.14"}');
      write('node_modules/expo-camera/package.json', '{"version":"58.0.3"}');
      write('node_modules/expo-camera/app.plugin.js', 'module.exports = {};');
      write('node_modules/expo-router/package.json', '{"version":"58.0.32"}');

      const pkg = await vscode.workspace.openTextDocument(path.join(root, 'package.json'));
      await vscode.window.showTextDocument(pkg);
      await waitFor('the version diagnostic', async () => (await issues(pkg)).some((i) => i.key === 'expo-video'), 20000);
      const version = vscode.languages.getDiagnostics(pkg.uri).find((d) => d.source === 'Dockside');
      assert.strictEqual(pkg.getText(version.range), '"~57.0.0"');
      assert.strictEqual(version.severity, vscode.DiagnosticSeverity.Warning);
      await fixFirst(pkg, 'Change to ~58.0.14');
      assert.ok(pkg.getText().includes('"expo-video": "~58.0.14"'));
      // Fixed in the unsaved text: the diagnostic goes away before saving.
      assert.ok(pkg.isDirty);
      await waitFor('the version diagnostic to go', async () => (await issues(pkg)).length === 0, 20000);

      const app = await vscode.workspace.openTextDocument(path.join(root, 'app.json'));
      await vscode.window.showTextDocument(app);
      await waitFor('the plugin diagnostics', async () => (await issues(app)).length === 2, 20000);
      const missing = vscode.languages.getDiagnostics(app.uri).find((d) => d.code === 'pluginMissing');
      assert.strictEqual(app.getText(missing.range), '"expo-missing-thing"');
      assert.strictEqual(missing.severity, vscode.DiagnosticSeverity.Error);
      await fixFirst(app, 'Remove expo-missing-thing from plugins');
      await waitFor('one plugin diagnostic left', async () => (await issues(app)).length === 1, 20000);
      await fixFirst(app, 'Add expo-camera to plugins');
      await waitFor('the plugin diagnostics to go', async () => (await issues(app)).length === 0, 20000);
      assert.deepStrictEqual(JSON.parse(app.getText()).expo.plugins, ['expo-router', 'expo-camera']);
      for (const doc of [pkg, app]) {
        await vscode.window.showTextDocument(doc);
        await vscode.commands.executeCommand('workbench.action.revertAndCloseActiveEditor');
      }
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });

  // docs/vscode/ship/eas.md, acceptance 1 and 2: the real EAS CLI on the example app (no eas.json, not linked to an
  // EAS project). Logged in or not, Refresh ends with a readable status, never a JSON-RPC error.
  check('reads the EAS account, offers the usual profiles without eas.json, and logs in from a terminal', async () => {
    const { profiles } = await daemon.connection.request('eas.profiles', {});
    assert.deepStrictEqual(profiles, []);
    const state = await vscode.commands.executeCommand('dockside.easRefresh');
    console.log(`      EAS: ${state.status}`);
    assert.strictEqual(state.busy, undefined);
    if (state.notLoggedIn) assert.match(state.status, /^Not logged in to Expo/);
    else assert.ok(state.account && /^(Logged in as|The app is not linked to an EAS project)/.test(state.status), state.status);
    assert.strictEqual(await vscode.commands.executeCommand('dockside.easOpenBuild', 'not a url'), false);
    const opened = new Promise((resolve) => {
      const sub = vscode.window.onDidOpenTerminal((t) => { if (t.name === 'EAS login') { sub.dispose(); resolve(t); } });
    });
    await vscode.commands.executeCommand('dockside.easLogin');
    const terminal = await opened;
    assert.strictEqual(terminal.creationOptions.cwd, api.app.root);
    terminal.dispose();
  });

  // docs/vscode/ship/translations.md, acceptance 1, 2 and 5, and "Unsaved editor text is what is read".
  check('lists the lab translations with their problems, writes a missing value saved and undoable, and marks text not translated', async () => {
    const fr = path.join(api.app.root, 'src', 'lab', 'i18n', 'locales', 'fr.json');
    const original = fs.readFileSync(fr, 'utf8');
    const probe = path.join(api.app.root, 'src', 'lab', `HardcodedCheck${Date.now()}.tsx`);
    try {
      const document = await vscode.workspace.openTextDocument(fr);
      await vscode.window.showTextDocument(document);
      // Unsaved text is what is read.
      const at = original.indexOf('Traductions');
      const draft = new vscode.WorkspaceEdit();
      draft.insert(document.uri, document.positionAt(at + 'Traductions'.length), ' (draft)');
      assert.ok(await vscode.workspace.applyEdit(draft));
      let scan = await vscode.commands.executeCommand('dockside.refreshTranslations');
      const lab = () => scan.catalogs.find((c) => c.languages.some((l) => l.file === fr));
      assert.ok(lab(), scan.catalogs.map((c) => c.name).join(', '));
      assert.strictEqual(lab().languages.find((l) => l.code === 'fr').entries['lab.title'].value, 'Traductions (draft)');
      await vscode.commands.executeCommand('undo');
      assert.strictEqual(document.getText(), original);
      await document.save();

      scan = await vscode.commands.executeCommand('dockside.refreshTranslations');
      const c = lab();
      assert.strictEqual(c.source, 'en');
      assert.strictEqual(c.problems['lab.save'].fr.problem, 'missing');
      assert.strictEqual(c.problems['lab.greeting'].fr.problem, 'placeholders');
      assert.strictEqual(c.problems['lab.save'].de.problem, 'same');
      assert.deepStrictEqual(c.unused, ['lab.legacy']);

      // The missing French "save": one edit, saved, the file's formatting kept, and one Undo puts it back.
      const written = await vscode.commands.executeCommand('dockside.l10n.setValue', { catalogId: c.id, language: 'fr', key: 'lab.save', value: 'Enregistrer' });
      assert.strictEqual(written, true);
      const expected = original.replace('"items": "{{count}} éléments"\n', '"items": "{{count}} éléments",\n    "save": "Enregistrer"\n');
      assert.notStrictEqual(expected, original);
      assert.strictEqual(document.getText(), expected);
      assert.ok(!document.isDirty, 'the edit was not saved');
      assert.strictEqual(fs.readFileSync(fr, 'utf8'), expected);
      await vscode.window.showTextDocument(document);
      await vscode.commands.executeCommand('undo');
      assert.strictEqual(document.getText(), original);
      await document.save();

      // The diagnostic, in a file of an app that uses an i18n library.
      fs.writeFileSync(probe, "import { Text, View } from 'react-native';\nimport i18n from 'i18n-js';\nexport const Probe = () => <View><Text>{i18n.t('a')}</Text><Text>Settings</Text></View>;\n");
      const probeDocument = await vscode.workspace.openTextDocument(probe);
      await vscode.window.showTextDocument(probeDocument);
      const found = await waitFor('the "Not translated" diagnostic', () => {
        const d = vscode.languages.getDiagnostics(probeDocument.uri).filter((x) => x.code === 'dockside.hardcodedText');
        return d.length ? d : undefined;
      }, 10000);
      assert.strictEqual(found.length, 1);
      assert.strictEqual(probeDocument.getText(found[0].range), 'Settings');
      await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
    } finally {
      if (fs.readFileSync(fr, 'utf8') !== original) fs.writeFileSync(fr, original);
      fs.rmSync(probe, { force: true });
    }
  });

  // Opt-in: the acceptance of docs/vscode/run-debug/run.md on a device nobody else uses (it boots it, and builds,
  // installs and relaunches the app on it). DOCKSIDE_E2E_DEVICE=<simulator UDID or emulator id>.
  const e2eDevice = process.env.DOCKSIDE_E2E_DEVICE;
  check('plans the screen tour, and says to run the app first without leaving the device changed', async () => {
    const c = daemon.connection;
    const plan = await c.request('tour.plan', {});
    assert.ok(Array.isArray(plan.routes) && Array.isArray(plan.skipped), JSON.stringify(plan));
    if (plan.routes.length) {
      // An app runs: a tour would ask first and take minutes; the hand test covers it.
      console.log(`      ${plan.routes.length} routes, left out: ${plan.skipped.join(', ') || 'none'}`);
      return;
    }
    const tasks = [];
    const offTask = c.on('preview/task', (t) => tasks.push(t));
    const result = await vscode.commands.executeCommand('dockside.tourCompare');
    offTask.dispose();
    assert.strictEqual(result.kind, 'screens');
    assert.ok(/^Run the app first/.test(result.note ?? ''), JSON.stringify(result));
    assert.strictEqual(tasks.length, 0, 'no tour started');
    assert.deepStrictEqual(await c.request('preview.results', {}), result);
    assert.strictEqual((await c.request('preview.getTask', {})).task ?? null, null);
    console.log(`      ${result.note}`);
  });

  if (e2eDevice) {
    const events = [];
    // Debug adapter trackers only attach to sessions that start after they are registered: register it before the
    // app runs, so the sessions the debugger check uses are covered.
    const stops = [];
    vscode.debug.registerDebugAdapterTrackerFactory('*', {
      createDebugAdapterTracker: (session) => ({
        onDidSendMessage: (m) => { if (m.type === 'event' && m.event === 'stopped') stops.push({ session, body: m.body }); },
      }),
    });
    const waitRun = (what, test, timeoutMs) => waitFor(what, () => {
      const failed = events.find((e) => e.event === 'run/state' && e.payload.state === 'failed');
      if (failed) assert.fail(`run failed: ${failed.payload.message}`);
      return events.find(test);
    }, timeoutMs);
    const runSteps = () => events.filter((e) => e.event === 'run/state').map((e) => e.payload.step ?? e.payload.state);

    check(`runs the app on ${e2eDevice}`, async () => {
      const c = daemon.connection;
      c.onAny((event, payload) => events.push({ event, payload, at: Date.now() }));
      await c.request('events.subscribe', { topics: ['process/output'] });
      await c.request('device.select', { id: e2eDevice });
      await vscode.commands.executeCommand('dockside.run');
      const launched = await waitRun('the app to launch', (e) => e.event === 'run/state' && e.payload.state === 'launched', 30 * 60000);
      const metro = events.filter((e) => e.event === 'metro/state').pop().payload;
      console.log(`      steps: ${runSteps().join(' → ')}`);
      console.log(`      launched ${launched.payload.appId} on ${launched.payload.device.name}; Metro on ${metro.port}${metro.external ? ' (external)' : ''}`);
      const builds = events.filter((e) => e.event === 'process/started' && e.payload.kind === 'build');
      console.log(`      build processes: ${builds.length}; output messages: ${events.filter((e) => e.event === 'process/output').length}`);
    });

    check('runs again without a native build', async () => {
      events.length = 0;
      const start = Date.now();
      await vscode.commands.executeCommand('dockside.run');
      await waitRun('the app to launch again', (e) => e.event === 'run/state' && e.payload.state === 'launched', 5 * 60000);
      const note = events.find((e) => e.event === 'run/buildNote' && e.payload.text);
      assert.ok(note, `no build note; steps: ${runSteps().join(' → ')}`);
      assert.ok(!events.some((e) => e.event === 'process/started' && e.payload.kind === 'build'), 'a build ran');
      console.log(`      ${((Date.now() - start) / 1000).toFixed(1)} s; note: ${note.payload.text}`);
    });

    check('reloads and opens the dev menu through the bundler', async () => {
      // Right after a launch the app may not be connected to the bundler's message socket yet.
      let delivered = false;
      for (const end = Date.now() + 30000; !delivered && Date.now() < end;) {
        delivered = (await daemon.connection.request('run.reload', {})).delivered;
        if (!delivered) await new Promise((r) => setTimeout(r, 1000));
      }
      assert.ok(delivered, 'Reload was not delivered');
    });

    // docs/vscode/run-debug/logs.md, acceptance 1, 2, 3 and 5.
    check('follows the native log and the JavaScript console, with links to the project', async () => {
      const c = daemon.connection;
      // It starts once the app's process is found, a moment after the launch.
      let processes = [];
      const native = await waitFor('the native log process', async () => {
        processes = (await c.request('run.getState', {})).processes;
        return processes.find((p) => p.kind === 'nativeLog');
      }, 20000).catch((e) => assert.fail(`${e.message}; alive: ${processes.map((p) => p.kind).join(', ')}`));
      console.log(`      native log: ${native.commandLine.slice(0, 100)}`);
      const nativeLines = events.filter((e) => e.event === 'process/output' && e.payload.id === native.id).length;
      console.log(`      native log output messages so far: ${nativeLines}`);

      await c.request('events.subscribe', { topics: ['log/entries'] });
      const lines = () => events.filter((e) => e.event === 'log/entries').flatMap((e) => e.payload);
      const file = path.join(api.app.root, 'src', 'app', 'index.tsx');
      const original = fs.readFileSync(file, 'utf8');
      const marker = `dockside check ${Date.now()}`;
      const at = original.split('\n').findIndex((l) => l.startsWith('export default function HomeScreen')) + 2; // 1-based line of the new statement
      try {
        const changed = original.split('\n');
        changed.splice(at - 1, 0, `  console.warn('${marker}');`);
        fs.writeFileSync(file, changed.join('\n'));
        const warn = await waitFor('the warning', () => lines().find((l) => l.text.includes(marker)), 60000);
        assert.strictEqual(warn.level, 'warn');
        assert.ok(warn.location, 'the warning has no location');
        assert.strictEqual(path.basename(warn.location.file), 'index.tsx', warn.location.file);
        assert.strictEqual(warn.location.line, at, `line ${warn.location.line}, expected ${at}`);
        console.log(`      warning at ${path.basename(warn.location.file)}:${warn.location.line}`);
      } finally {
        fs.writeFileSync(file, original);
      }

      const { execFileSync } = require('node:child_process');
      const device = (await c.request('device.list', {})).devices.find((d) => d.id === e2eDevice);
      const url = 'expoapp://shop/crash';
      if (device.platform === 'ios') execFileSync('xcrun', ['simctl', 'openurl', e2eDevice, url]);
      else {
        const sdk = process.env.ANDROID_HOME || path.join(require('node:os').homedir(), 'Library/Android/sdk');
        execFileSync(path.join(sdk, 'platform-tools', 'adb'), ['shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-d', url]);
      }
      const crash = await waitFor('the render error', () => lines().find((l) => l.level === 'error' && l.stack.some((f) => f.file.endsWith(path.join('shop', 'crash.tsx')))), 60000)
        .catch((e) => {
          const errors = lines().filter((l) => l.level === 'error').map((l) => `${l.text.slice(0, 80)} [${l.stack.slice(0, 3).map((f) => path.basename(f.file)).join(', ')}]`);
          throw new Error(`${e.message}; errors seen: ${errors.join(' | ') || 'none'}`);
        });
      const frames = crash.stack.filter((f) => f.projectSource).slice(0, 3).map((f) => `${path.basename(f.file)}:${f.line}`);
      console.log(`      render error: ${crash.text.split('\n')[0].slice(0, 80)}; project frames ${frames.join(', ')}`);
      await c.request('events.unsubscribe', { topics: ['log/entries'] });
    });

    // docs/vscode/run-debug/debugger.md, acceptance 1 to 5.
    // docs/vscode/run-debug/network.md, acceptance 1 and 3 to 6, with requests the app sends itself (Edit and Resend):
    // capture, details and body, cURL, mock, fail, a breakpoint, Offline and Slow 3G, rules kept over a reload.
    check('captures the app\'s requests, and mocks, fails, holds and throttles them', async () => {
      const c = daemon.connection;
      const seen = [];
      const off = c.on('network/requests', (batch) => seen.push(...batch));
      await c.request('events.subscribe', { topics: ['network/requests'] });
      const base = 'https://dummyjson.com/products';
      const done = (url, timeoutMs = 30000) => waitFor(`${url} to finish`, () => [...seen].reverse().find((r) => r.url === url && r.finished), timeoutMs);
      // The app connects to Dockside a moment after it launches (and again after a reload): wait for it.
      const send = async (url) => {
        let error;
        await waitFor(`the app to send ${url}`, async () => {
          error = (await c.request('network.resend', { draft: { method: 'GET', url, headers: [['Accept', 'application/json']] } })).error;
          if (error && !/not connected|Try again in a moment/.test(error)) assert.fail(`${url} not sent: ${error}`);
          return !error;
        }, 60000);
      };
      const bodyOf = async (r) => JSON.parse((await c.request('network.body', { id: r.id })).body);
      try {
        // Capture, details, body and cURL.
        await send(`${base}/1?select=title`);
        const first = await done(`${base}/1?select=title`);
        assert.strictEqual(first.status, 200, JSON.stringify(first));
        const details = await c.request('network.details', { id: first.id });
        assert.ok(details.responseHeaders.length > 0, 'no response headers');
        assert.ok((await bodyOf(first)).title, 'no title in the body');
        const { draft } = await c.request('network.draft', { id: first.id });
        assert.match((await c.request('network.curl', { draft })).command, /^curl 'https:\/\/dummyjson\.com\/products\/1\?select=title'/);
        console.log(`      captured ${first.method} ${first.url}: ${first.status}, ${first.size} B, ${first.durationMillis} ms`);

        // Mock and fail rules.
        await c.request('network.setRules', { rules: [
          { url: '/products/2', action: 'mock', status: 201, body: '{"title":"Mocked"}', contentType: 'application/json', delayMs: 0 },
          { url: '/products/3', action: 'fail', status: 200, body: '', contentType: 'application/json', delayMs: 0 },
          { url: '/products/4', action: 'pause', status: 200, body: '', contentType: 'application/json', delayMs: 0 },
        ] });
        await send(`${base}/2`);
        const mocked = await done(`${base}/2`);
        assert.strictEqual(mocked.status, 201);
        assert.strictEqual((await bodyOf(mocked)).title, 'Mocked');
        await send(`${base}/3`);
        assert.ok((await done(`${base}/3`)).error, 'the fail rule did not fail it');

        // A breakpoint holds the request until it is continued.
        await send(`${base}/4?select=title`);
        const held = await waitFor('the request to be held', async () => (await c.request('network.getLab', {})).held[0], 15000);
        assert.ok(held.url.endsWith('/products/4?select=title'), held.url);
        assert.ok(![...seen].some((r) => r.url === `${base}/4?select=title` && r.finished), 'finished while held');
        await c.request('network.release', { id: held.id, proceed: true });
        assert.strictEqual((await done(`${base}/4?select=title`)).status, 200);

        // The rules still apply after a reload (pushed again on reconnect).
        assert.ok((await c.request('run.reload', {})).delivered, 'Reload was not delivered');
        // Reload returns once it is asked for: a request sent just after can still leave from the old JS
        // context and die with it. Send again until one sent from the new context finishes.
        let afterReload;
        for (let attempt = 1; !afterReload; attempt++) {
          const again = `${base}/2?after=reload&attempt=${attempt}`;
          await send(again);
          afterReload = await done(again, 8000).catch((e) => {
            if (attempt >= 5) throw e;
          });
        }
        assert.strictEqual((await bodyOf(afterReload)).title, 'Mocked', 'the mock did not survive the reload');

        // Throttling: Offline fails, Slow 3G is slower.
        await c.request('network.setRules', { rules: [] });
        await c.request('network.setProfile', { profile: 'offline' });
        await send(`${base}/5?offline`);
        assert.ok((await done(`${base}/5?offline`)).error, 'Offline did not fail it');
        await c.request('network.setProfile', { profile: 'slow3g' });
        await send(`${base}/5?select=title&slow`);
        const slow = await done(`${base}/5?select=title&slow`);
        assert.ok(slow.durationMillis >= 400, `Slow 3G took ${slow.durationMillis} ms`);
        console.log(`      Slow 3G: ${slow.durationMillis} ms (no throttling: ${first.durationMillis} ms)`);

        // Clear.
        const cleared = new Promise((resolve) => { const o = c.on('network/cleared', () => { o.dispose(); resolve(); }); });
        await c.request('network.clear', {});
        await cleared;
        assert.strictEqual((await c.request('network.list', {})).requests.length, 0);
      } finally {
        off.dispose();
        await c.request('network.setProfile', { profile: 'none' }).catch(() => undefined);
        await c.request('network.setRules', { rules: [] }).catch(() => undefined);
        await c.request('events.unsubscribe', { topics: ['network/requests'] }).catch(() => undefined);
      }
    });

    // docs/vscode/run-debug/router.md, acceptance 2 and 3 (and 4 on Android, where a deep link needs no confirmation).
    check('shows the app\'s route, opens paths inside the app, goes back and home', async () => {
      const c = daemon.connection;
      const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      const route = async () => (await c.request('router.state', {})).current;
      const at = async (path) => {
        let last;
        await waitFor(`the app at ${path}`, async () => (last = await route())?.display === path, 20000)
          .catch((e) => { throw new Error(`${e.message}; it shows ${JSON.stringify(last)}`); });
      };
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await waitFor('the current route', route, 20000);
      await c.request('router.open', { target: '/shop' });
      await at('/shop');
      await c.request('router.open', { target: '/shop/cart' });
      await at('/shop/cart');
      assert.ok((await route()).canGoBack, 'Back is not possible from the cart');
      await vscode.commands.executeCommand('dockside.navigateBack');
      await at('/shop');
      await c.request('router.open', { target: 'explore' });
      await at('/explore');
      if (device.platform === 'android') {
        await c.request('router.open', { target: 'expoapp://tour' });
        await at('/tour');
      }
      await vscode.commands.executeCommand('dockside.openRoute', '/');
      await at('/');
      console.log(`      routes: ${(await c.request('router.state', {})).routes.length}; ended at ${(await route()).display}`);
    });

    // docs/vscode/inspect/element-inspector.md, acceptance 1, 2, 4 and 5 (the hierarchy menu, 3, and the agent's
    // outline, 6, are checked by hand). The title's outline comes from following the cursor; Inspect then looks at its
    // centre and opens the source.
    check('follows the editor cursor to the element on the device, inspects it and opens its code', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await c.request('router.open', { target: '/' });
      await waitFor('the home screen', async () => (await c.request('router.state', {})).current?.display === '/', 20000);
      await new Promise((r) => setTimeout(r, 1000)); // the screen's transition
      const file = path.join(api.app.root, 'src', 'app', 'index.tsx');
      const lines = fs.readFileSync(file, 'utf8').split('\n');
      const titleLine = lines.findIndex((l) => l.includes('<ThemedText type="title"'));
      const titleColumn = lines[titleLine].indexOf('<');
      const outlines = [];
      const statuses = [];
      const subs = [
        c.on('inspector/highlight', (e) => outlines.push(e.rect)),
        c.on('inspector/followStatus', (e) => statuses.push(e.text)),
      ];
      try {
        // 5: the cursor in the title's tag selects it on the device.
        const editor = await vscode.window.showTextDocument(vscode.Uri.file(file), { preview: false });
        await new Promise((r) => setTimeout(r, 1700)); // past the window in which a cursor move is Dockside's own
        const inTag = new vscode.Position(titleLine, titleColumn + 3);
        editor.selection = new vscode.Selection(inTag, inTag);
        const rect = await waitFor('the title outlined from the cursor', async () => outlines.find((r) => r && r.width > 0), 20000);
        assert.ok(rect.x >= 0 && rect.y >= 0 && rect.x + rect.width <= 1.01 && rect.y + rect.height <= 1.01, `outline off the screen: ${JSON.stringify(rect)}`);
        // 1 and 2: Inspect at its centre finds the title, the hover outlines it, and its code opens.
        await vscode.commands.executeCommand('dockside.inspect.toggle', true);
        assert.strictEqual((await c.request('inspector.getState', {})).on, true);
        const centre = { x: rect.x + rect.width / 2, y: rect.y + rect.height / 2 };
        assert.ok((await c.request('inspector.hover', centre)).highlight, 'no outline under the pointer');
        const result = await c.request('inspector.inspectAt', { ...centre, select: true });
        const title = result.components.find((it) => it.location && it.location.file === file && it.location.line === titleLine + 1);
        assert.ok(title, `the title's JSX is not among ${JSON.stringify(result.components.map((it) => [it.name, it.location && `${path.basename(it.location.file)}:${it.location.line}`]))}`);
        assert.ok(result.primary !== undefined && result.primary !== null, 'no component to open');
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
        assert.strictEqual((await c.request('inspector.open', { name: title.name, location: title.location })).opened, true);
        const opened = await waitFor('the title in the editor', async () => {
          const e = vscode.window.activeTextEditor;
          return e && e.document.uri.fsPath === file && e.selection.active.line === titleLine ? e : undefined;
        }, 10000);
        // Opening the code is not the developer choosing another element: no status, no new selection.
        const before = outlines.length;
        await new Promise((r) => setTimeout(r, 600));
        assert.strictEqual(outlines.length, before, 'opening the code changed the selection');
        // 4: Inspect off.
        await vscode.commands.executeCommand('dockside.inspect.toggle', false);
        assert.strictEqual((await c.request('inspector.getState', {})).on, false);
        // 5: a tag of another screen is not on the device's screen.
        await new Promise((r) => setTimeout(r, 1200));
        const explore = path.join(api.app.root, 'src', 'app', 'explore.tsx');
        const other = await vscode.window.showTextDocument(vscode.Uri.file(explore), { preview: false });
        const exploreLines = other.document.getText().split('\n');
        const tagLine = exploreLines.findIndex((l) => /^\s*<ThemedText/.test(l));
        const at = new vscode.Position(tagLine, exploreLines[tagLine].indexOf('<') + 2);
        other.selection = new vscode.Selection(at, at);
        const status = await waitFor('the off-screen status', async () => statuses.find((t) => t && t.includes('is not on the device')), 20000);
        assert.match(status, /explore\.tsx:\d+\) is not on the device's screen, which shows \//);
        console.log(`      outline ${['x', 'y', 'width', 'height'].map((k) => rect[k].toFixed(2)).join(' ')}; ${result.components.length} components, primary ${result.components[result.primary].name}; opened ${path.basename(opened.document.fileName)}:${titleLine + 1}`);
      } finally {
        subs.forEach((s) => s.dispose());
        await vscode.commands.executeCommand('dockside.inspect.toggle', false);
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
      }
    });

    // docs/vscode/inspect/components-tree.md, acceptance 1, 2, 4 to 7. Search (3) is the webview's: unit tested.
    check('shows the component tree live while watched, with details, edits and the code behind', async () => {
      const c = daemon.connection;
      const trees = [];
      const outlines = [];
      const subs = [c.on('components/tree', (e) => trees.push(e)), c.on('inspector/highlight', (e) => outlines.push(e.rect))];
      const all = (roots) => roots.flatMap((n) => [n, ...all(n.children ?? [])]);
      const named = (state, name) => state && state.tree && all(state.tree.roots).find((n) => n.name === name || n.name.startsWith(`${name}(`));
      const now = () => c.request('components.getTree', {});
      try {
        await c.request('router.open', { target: '/' });
        await waitFor('the home screen', async () => (await c.request('router.state', {})).current?.display === '/', 20000);
        // 1: watching gives the tree (as an event too: the first is counted below), which follows the app to Explore.
        assert.strictEqual((await c.request('components.watch', { owner: 'e2e', on: true })).watching, true);
        await waitFor('a tree event', async () => trees.find((t) => t.tree), 20000);
        const home = await waitFor('HomeScreen in the tree', async () => named(await now(), 'HomeScreen'), 20000);
        await c.request('router.open', { target: '/explore' });
        await waitFor('TabTwoScreen in the tree', async () => named(await now(), 'TabTwoScreen'), 20000);
        const plain = all((await now()).tree.roots).length;
        const hosts = (t) => all(t.tree.roots).filter((n) => n.host).length;
        const plainHosts = hosts(await now());
        // 2: host views.
        await c.request('components.setIncludeHost', { on: true });
        const withHost = await waitFor('host views', async () => { const t = await now(); return t.includeHost && hosts(t) > plainHosts ? t : undefined; }, 20000);
        assert.ok(all(withHost.tree.roots).length > plain, 'no more nodes with host views');
        await c.request('components.setIncludeHost', { on: false });
        await waitFor('no host views', async () => { const t = await now(); return !t.includeHost && hosts(t) === plainHosts; }, 20000);
        // 4: selecting outlines it on the device; its details list props and hooks.
        const screen = named(await now(), 'TabTwoScreen');
        await c.request('components.select', { id: screen.id });
        const rect = await waitFor('the outline of the selection', async () => outlines.find((r) => r && r.width > 0), 10000);
        const details = (await c.request('components.details', { id: screen.id })).details;
        assert.match(details.name, /^TabTwoScreen/);
        assert.ok(details.owners.length > 0, 'no Rendered by');
        // 6: Defined in opens the screen's file.
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
        assert.strictEqual((await c.request('components.open', { id: screen.id, usage: false })).opened, true);
        const explore = path.join(api.app.root, 'src', 'app', 'explore.tsx');
        await waitFor('explore.tsx in the editor', async () => vscode.window.activeTextEditor?.document.uri.fsPath === explore, 10000);
        assert.ok(details.definition && details.definition.file === explore, `defined in ${JSON.stringify(details.definition)}`);
        // 5: on the dev lab, a useState value set from here is what the app renders.
        await c.request('router.open', { target: '/dev-lab' });
        const lab = await waitFor('PerfLab in the tree', async () => named(await now(), 'PerfLab'), 20000);
        const labDetails = (await c.request('components.details', { id: lab.id })).details;
        const tick = labDetails.hooks.find((h) => h.kind === 'State');
        assert.ok(tick && tick.value.editable, `no editable state in ${JSON.stringify(labDetails.hooks.map((h) => h.kind))}`);
        assert.strictEqual((await c.request('components.edit', { id: lab.id, kind: 'hook', index: tick.index, path: tick.value.path ?? [], value: 5000 })).applied, true);
        const shown = await waitFor('SlowList rendering the new value', async () => {
          const list = named(await now(), 'SlowList');
          const props = list && (await c.request('components.details', { id: list.id })).details?.props;
          const value = props && Number(props.find((p) => p.name === 'tick')?.preview);
          return value >= 5000 ? value : undefined;
        }, 15000);
        // 7: no tree once nothing watches, though the dev lab renders every 1.5 s.
        await c.request('components.watch', { owner: 'e2e', on: false });
        await new Promise((r) => setTimeout(r, 1000));
        const count = trees.length;
        await new Promise((r) => setTimeout(r, 4000));
        assert.strictEqual(trees.length, count, 'the tree kept coming without a watcher');
        console.log(`      ${plain} components, ${all(withHost.tree.roots).length} with host views (${[...new Set(all(withHost.tree.roots).filter((n) => n.host).map((n) => n.name))].slice(0, 4).join(', ')}); outline ${['x', 'y', 'width', 'height'].map((k) => rect[k].toFixed(2)).join(' ')}; ${plainHosts} host views without them; ${home.name}; tick set, SlowList shows ${shown}`);
      } finally {
        subs.forEach((s) => s.dispose());
        await c.request('components.watch', { owner: 'e2e', on: false }).catch(() => undefined);
        await c.request('components.setIncludeHost', { on: false }).catch(() => undefined);
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
      }
    });

    // docs/vscode/inspect/styles.md, acceptance 1 to 4, 6 and 7. The file Write to Code edits is put back after.
    check('edits an element\'s style live, shows its box model and layout, and writes it to the code', async () => {
      const c = daemon.connection;
      const targets = [];
      const overlays = [];
      const subs = [c.on('style/target', (e) => targets.push(e)), c.on('layout/overlay', (e) => overlays.push(e))];
      let restore;
      try {
        await c.request('router.open', { target: '/' });
        await waitFor('the home screen', async () => (await c.request('router.state', {})).current?.display === '/', 20000);
        // 1: a pick on the device selects the host view under it; its style says where its JSX is.
        let picked;
        for (const [x, y] of [[0.5, 0.72], [0.5, 0.8], [0.5, 0.6], [0.3, 0.75], [0.5, 0.5]]) {
          const result = await c.request('inspector.inspectAt', { x, y, select: true });
          if (!result.components?.length) continue;
          const { id } = await c.request('style.getTarget', {});
          const styles = id !== undefined && id !== null ? (await c.request('style.get', { id })).styles : undefined;
          if (styles?.location) {
            picked = { id, styles };
            break;
          }
        }
        assert.ok(picked, 'no element with a project location under the points tried');
        await waitFor('the pick in style/target', async () => targets.find((t) => t.id === picked.id), 5000);
        const host = picked.styles.hostId;
        const before = (await c.request('layout.boxModel', { id: host })).box;
        assert.ok(before && before.width > 0, `box model ${JSON.stringify(before)}`);
        // 2: a value changed on the device is an override, and the layout follows it.
        // paddingTop: a `padding` would lose to a paddingTop or paddingVertical the app sets.
        assert.strictEqual((await c.request('style.set', { id: host, prop: 'paddingTop', value: '24' })).applied, true);
        let last;
        const changed = await waitFor('paddingTop 24 in the box model', async () => {
          last = (await c.request('layout.boxModel', { id: host })).box;
          return last && last.padding.top === 24 ? last : undefined;
        }, 5000).catch((e) => { throw new Error(`${e.message}: ${JSON.stringify(last?.padding)}`); });
        assert.strictEqual((await c.request('style.get', { id: host })).styles.overrides.paddingTop, 24);
        // 6: the Layout overlay outlines the views and focuses the selection.
        const on = await c.request('layout.setEnabled', { on: true });
        assert.strictEqual(on.on, true);
        const overlay = await waitFor('an overlay with the focus', async () => overlays.find((o) => o.overlay?.focus?.id === host)?.overlay ?? (on.overlay?.focus?.id === host ? on.overlay : undefined), 5000);
        assert.ok(overlay.boxes.length > 3, `${overlay.boxes.length} boxes`);
        assert.strictEqual((await c.request('layout.setEnabled', { on: false })).on, false);
        // 4: Write to Code edits the JSX (or the style sheet it uses) and saves it.
        const file = picked.styles.location.file;
        const fs = require('node:fs');
        // Every source file of the app, as the style sheet may be imported from another folder.
        const files = new Map();
        const walk = (dir) => fs.readdirSync(dir, { withFileTypes: true }).forEach((d) => {
          const full = path.join(dir, d.name);
          if (d.isDirectory() && d.name !== 'node_modules' && !d.name.startsWith('.')) walk(full);
          else if (/\.[jt]sx?$/.test(d.name)) files.set(full, fs.readFileSync(full, 'utf8'));
        });
        walk(path.join(api.app.root, 'src'));
        assert.ok(files.has(file), `${file} is not under src`);
        restore = async () => {
          for (const [f, text] of files) if (fs.readFileSync(f, 'utf8') !== text) fs.writeFileSync(f, text);
          await vscode.commands.executeCommand('workbench.action.revertAndCloseActiveEditor').then(undefined, () => undefined);
        };
        const written = await api.writeStyle(picked.styles.location, (await c.request('style.get', { id: host })).styles.overrides);
        assert.ok(written.written, written.message);
        const edited = [...files.keys()].find((f) => fs.readFileSync(f, 'utf8') !== files.get(f));
        assert.ok(edited && /paddingTop: 24/.test(fs.readFileSync(edited, 'utf8')), `nothing written (${written.message})`);
        // 3: Reset puts back the app's own value.
        assert.strictEqual((await c.request('style.reset', { id: host })).applied, true);
        assert.deepStrictEqual((await c.request('style.get', { id: host })).styles.overrides ?? {}, {});
        await restore();
        restore = undefined;
        // 7: an element that is gone is dropped, with the reason, when the screen changes (an unchanged tree is not sent
        // again, so the check runs on a real change).
        await c.request('style.select', { id: 987654 });
        await c.request('components.watch', { owner: 'e2e-styles', on: true });
        await c.request('router.open', { target: '/explore' });
        const dropped = await waitFor('the selection dropped', async () => targets.find((t) => (t.id === undefined || t.id === null) && t.reason), 15000);
        console.log(`      ${picked.styles.owner ?? ''} › ${picked.styles.element} at ${path.basename(file)}:${picked.styles.location.line}; padding ${before.padding.top ?? 'auto'} → ${changed.padding.top}; ${overlay.boxes.length} boxes; ${written.message}; "${dropped.reason}"`);
      } finally {
        subs.forEach((s) => s.dispose());
        if (restore) await restore();
        await c.request('layout.setEnabled', { on: false }).catch(() => undefined);
        await c.request('components.watch', { owner: 'e2e-styles', on: false }).catch(() => undefined);
        await c.request('style.select', {}).catch(() => undefined);
        await c.request('router.open', { target: '/' }).catch(() => undefined);
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
      }
    });

    // docs/vscode/inspect/component-previews.md, acceptance 1 to 5 and Stop. The baseline pictures it saves are removed.
    check('shows a preview from its lens, edits its props, captures the matrix and compares it with a baseline', async () => {
      const c = daemon.connection;
      const fs = require('node:fs');
      const opened = [];
      const tasks = [];
      const subs = [c.on('preview/open', (e) => opened.push(e.preview ?? null)), c.on('preview/task', (e) => tasks.push(e))];
      const baselines = path.join(api.app.root, '.dockside', 'previews');
      const hadBaselines = fs.existsSync(baselines);
      try {
        // 1: a lens above each preview() call of a file that imports dockside-preview.
        const lab = path.join(api.app.root, 'src', 'app', 'dev-lab.tsx');
        const document = await vscode.workspace.openTextDocument(lab);
        await vscode.window.showTextDocument(document);
        const calls = document.getText().split('\n').filter((l) => /^preview\(/.test(l)).length;
        const lenses = await waitFor('the preview lenses', async () => {
          const all = await vscode.commands.executeCommand('vscode.executeCodeLensProvider', document.uri);
          const ours = (all ?? []).filter((l) => l.command?.command === 'dockside.preview.showAt');
          return ours.length ? ours : undefined;
        }, 10000);
        assert.strictEqual(lenses.length, calls);
        // 2: the list has one entry per call (the daemon asks the extension how many calls each file has).
        const list = await waitFor('ThemeCard in the previews', async () => {
          const r = await c.request('preview.list', {});
          return r.previews.some((p) => p.title === 'ThemeCard') ? r.previews : undefined;
        }, 20000);
        assert.strictEqual(list.filter((p) => p.title === 'ThemeCard').length, 1);
        const card = list.find((p) => p.title === 'ThemeCard');
        // The lens on ThemeCard's line shows it alone.
        const lens = lenses.find((l) => l.range.start.line + 1 === card.location.line);
        assert.ok(lens, `no lens on line ${card.location.line}`);
        await vscode.commands.executeCommand(lens.command.command, ...lens.command.arguments);
        await waitFor('ThemeCard shown', async () => opened.find((p) => p?.title === 'ThemeCard'), 15000).catch(async (e) => {
          const shown = (await c.request('preview.getOpen', {})).preview;
          throw new Error(`${e.message}: the lens on line ${card.location.line} opened ${shown ? `${shown.title} (line ${shown.location?.line})` : 'nothing'}`);
        });
        assert.strictEqual((await c.request('preview.getOpen', {})).preview?.id, card.id);
        // 3: the props form: the element's props, then those the component declares and the element leaves out.
        const product = list.find((p) => p.title === 'ProductCard');
        assert.ok(product, `no ProductCard in ${list.map((p) => p.title).join(', ')}`);
        const productProps = (await c.request('preview.props', { id: product.id })).props;
        const index = productProps.find((p) => p.name === 'index');
        assert.deepStrictEqual(index && { set: index.set, type: index.type, value: index.value }, { set: false, type: 'number', value: 0 });
        assert.ok(productProps.some((p) => p.name === 'onPress' && p.type === 'function' && !p.editable), JSON.stringify(productProps));
        const cardProps = (await c.request('preview.props', { id: card.id })).props;
        assert.strictEqual(cardProps.find((p) => p.name === 'highlighted')?.value, true);
        assert.strictEqual((await c.request('preview.setProps', { id: card.id, values: { highlighted: false } })).applied, true);
        await waitFor('highlighted off', async () => (await c.request('preview.props', { id: card.id })).props.find((p) => p.name === 'highlighted')?.value === false, 5000);
        // 4: the matrix: light, dark, largest text, narrow, landscape where the device rotates; the device put back.
        const matrix = await c.request('preview.matrix', { id: card.id });
        assert.ok(matrix.image && fs.existsSync(matrix.image), JSON.stringify(matrix));
        assert.deepStrictEqual(matrix.shots.slice(0, 4), ['Light', 'Dark', 'Largest text', 'Narrow (320 pt)']);
        assert.ok(tasks.some((t) => t.task === 'Preview Matrix' && /Capturing Dark/.test(t.text ?? '')), JSON.stringify(tasks.slice(0, 5)));
        assert.ok(!(await c.request('preview.getTask', {})).task);
        // 5: a baseline of the card, then the comparison of it.
        const saved = await c.request('preview.saveBaseline', { ids: [card.id] });
        assert.strictEqual(saved.saved, 1);
        assert.ok(fs.readdirSync(saved.dir).some((f) => /^ThemeCard-dev-lab-\d+\.png$/.test(f)), fs.readdirSync(saved.dir).join(', '));
        const compared = await c.request('preview.compare', { ids: [card.id] });
        assert.strictEqual(compared.results.length, 1);
        assert.strictEqual(compared.results[0].baselineMissing, false);
        assert.strictEqual(compared.results[0].id, card.id);
        // Stop: a baseline of every preview, stopped at its first capture.
        const all = c.request('preview.saveBaseline', {});
        await waitFor('the baseline running', async () => (await c.request('preview.getTask', {})).task === 'Save Baseline', 10000);
        await c.request('preview.stop', {});
        const stopped = await all;
        assert.strictEqual(stopped.stopped, true);
        // Back to the app.
        await c.request('preview.close', {});
        await waitFor('the preview closed', async () => opened[opened.length - 1] === null, 5000);
        console.log(`      ${lenses.length} lenses, ${list.length} previews; ProductCard declares index (default 0); matrix ${matrix.shots.join(', ')}; ThemeCard changed ${(compared.results[0].changedShare * 100).toFixed(2)}%; stopped after ${stopped.saved} pictures`);
      } finally {
        subs.forEach((s) => s.dispose());
        await c.request('preview.stop', {}).catch(() => undefined);
        await c.request('preview.close', {}).catch(() => undefined);
        if (!hadBaselines) fs.rmSync(baselines, { recursive: true, force: true });
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
      }
    });

    // docs/vscode/inspect/accessibility.md, acceptance 1 to 8: the checks as you type and their fixes, the audit of the
    // lab screen, its issues in the editor, the outline, the baseline, the exports and a full audit that puts the device
    // back. The baseline file and the reports are removed.
    check('audits the accessibility lab, shows its issues in the editor, and puts the device back after a full audit', async () => {
      const c = daemon.connection;
      const fs = require('node:fs');
      const os = require('node:os');
      const { execFileSync } = require('node:child_process');
      const outlines = [];
      const sub = c.on('a11y/outline', (e) => outlines.push(e));
      const baseline = path.join(api.app.root, '.dockside', 'accessibility-baseline.json');
      const hadBaseline = fs.existsSync(baseline);
      const reports = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-a11y-'));
      const lab = path.join(api.app.root, 'src', 'app', 'a11y-lab.tsx');
      const ours = (uri) => vscode.languages.getDiagnostics(uri).filter((d) => d.source === 'Dockside');
      try {
        // 1: as you type, on the lab's code, with the reference and a fix.
        const document = await vscode.workspace.openTextDocument(lab);
        await vscode.window.showTextDocument(document);
        const typed = await waitFor('the checks as you type', async () => {
          const found = ours(document.uri).filter((d) => !d.message.startsWith('Accessibility:'));
          return found.some((d) => d.code === 'keyboard-unreachable' && /WCAG/.test(d.message)) ? found : undefined;
        }, 15000);
        const unreachable = typed.find((d) => d.code === 'keyboard-unreachable');
        // VS Code cancels a request when the file's code action providers change (the built-in ones register as the
        // file opens): asked again, as the light bulb does.
        const actions = await waitFor('the quick fixes', async () => {
          const found = await vscode.commands.executeCommand('vscode.executeCodeActionProvider', document.uri, unreachable.range).catch(() => []);
          return found.some((a) => a.title === 'Remove focusable') ? found : undefined;
        }, 10000);
        assert.ok(actions.some((a) => a.title === 'Remove focusable'), actions.map((a) => a.title).join(', '));
        const fixAll = await waitFor('the fix-all on save', async () => {
          const found = await vscode.commands.executeCommand('vscode.executeCodeActionProvider', document.uri, unreachable.range, 'source.fixAll.dockside').catch(() => []);
          return found.find((a) => a.title === 'Fix all accessibility problems in this file');
        }, 10000);
        assert.ok(fixAll.edit.size === 1 && fixAll.edit.get(document.uri).length > 0, `${fixAll.edit.get(document.uri).length} edits for ${typed.length} problems`);
        // 2: the audit of the lab screen: issues, the screen reader's order and the native tree.
        // Opened again while waiting: right after a launch the app's router may not take it yet.
        let tries = 0;
        await waitFor('the lab shown', async () => {
          if (tries++ % 6 === 0) await c.request('router.open', { target: '/a11y-lab' });
          return /a11y-lab/.test((await c.request('router.state', {})).current?.display ?? '') || undefined;
        }, 30000);
        await new Promise((r) => setTimeout(r, 1500));
        const audited = await c.request('a11y.audit', { scope: 'screen' });
        const result = audited.result;
        assert.ok(result && result.issues.length > 0, JSON.stringify(audited).slice(0, 300));
        assert.ok(result.focus.length > 0);
        // 3: the issues on the JSX that creates them, and the code opened from one.
        const located = await waitFor('the audit in the editor', async () => {
          const r = await c.request('a11y.locations', {});
          return r.locations.some((l) => l.file === lab) ? r.locations : undefined;
        }, 20000);
        await waitFor('an audit diagnostic', async () => ours(document.uri).some((d) => d.message.startsWith('Accessibility:')) || undefined, 10000);
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
        const one = located.find((l) => l.file === lab);
        assert.strictEqual((await c.request('a11y.open', { issue: one.index })).opened, true);
        await waitFor('the lab opened', async () => vscode.window.activeTextEditor?.document.uri.fsPath === lab || undefined, 10000);
        // 4: outlined on the device: one box per issue with a frame.
        await c.request('a11y.setOutlined', { on: true });
        const boxes = await waitFor('the outline', async () => outlines.find((o) => o.on), 5000);
        assert.strictEqual(boxes.boxes.length, result.issues.filter((i) => i.frame).length);
        await c.request('a11y.setOutlined', { on: false });
        // 5: a baseline, then the same screen again: nothing new.
        assert.strictEqual((await c.request('a11y.saveBaseline', {})).path, baseline);
        const again = (await c.request('a11y.audit', { scope: 'screen' })).result;
        assert.ok(again.comparison, 'no comparison with the baseline');
        // 6: the three reports.
        for (const name of ['accessibility.html', 'accessibility.json', 'accessibility.xml']) {
          const exported = await c.request('a11y.export', { path: path.join(reports, name) });
          assert.ok(fs.statSync(exported.path).size > 200, name);
        }
        assert.ok(JSON.parse(fs.readFileSync(path.join(reports, 'accessibility.json'), 'utf8')));
        // 7: a full audit in dark mode only: the appearance is put back.
        const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
        const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(os.homedir(), 'Library/Android/sdk');
        const dark = () => (device.platform === 'ios'
          ? execFileSync('xcrun', ['simctl', 'ui', e2eDevice, 'appearance'], { encoding: 'utf8' }).trim() === 'dark'
          : /yes/.test(execFileSync(path.join(sdk, 'platform-tools', 'adb'), ['shell', 'cmd', 'uimode', 'night'], { encoding: 'utf8' })));
        const wasDark = dark();
        const full = (await c.request('a11y.audit', { scope: 'full', steps: ['dark'] })).result;
        assert.ok(full && full.full, 'not a full audit');
        assert.strictEqual(dark(), wasDark);
        // 8: cancelled while it runs.
        const running = c.request('a11y.audit', { scope: 'full', steps: ['motion', 'dark'] });
        await waitFor('the full audit running', async () => (await c.request('a11y.getTask', {})).task || undefined, 10000);
        await c.request('a11y.cancel', {});
        assert.strictEqual((await running).stopped, true);
        assert.strictEqual(dark(), wasDark);
        console.log(`      ${typed.length} problems as you type; ${result.issues.length} issues, ${result.focus.length} ${result.screenReader} stops, `
          + `native tree ${result.native ? result.native.length : 'unavailable'}; ${located.length} in the code; ${boxes.boxes.length} outlined; full audit ${full.issues.length} issues`);
      } finally {
        sub.dispose();
        await c.request('a11y.cancel', {}).catch(() => undefined);
        await c.request('a11y.setOutlined', { on: false }).catch(() => undefined);
        if (!hadBaseline) fs.rmSync(baseline, { force: true });
        fs.rmSync(reports, { recursive: true, force: true });
        await c.request('router.open', { target: '/' }).catch(() => undefined);
        await vscode.commands.executeCommand('workbench.action.closeAllEditors');
      }
    });

    // docs/vscode/inspect/design-overlay.md, acceptance 1, 2, 3 and 6 (what is drawn, and pasting and Figma, 4 and 5, are
    // checked by hand). The design follows the route: this screen's first, then every screen's.
    check('keeps a design per screen and for every screen, and follows the route', async () => {
      const c = daemon.connection;
      const folder = path.join(api.app.root, '.dockside', 'design');
      const index = path.join(folder, 'designs.json');
      const before = fs.existsSync(index) ? fs.readFileSync(index, 'utf8') : undefined;
      const original = (await c.request('design.state', {})).settings;
      const image = path.join(api.app.root, 'assets', 'images', 'icon.png');
      const shown = async () => (await c.request('design.state', {})).shown;
      const go = async (target, display) => {
        let tries = 0;
        await waitFor(`the app at ${display}`, async () => {
          if (tries++ % 10 === 0) await c.request('router.open', { target });
          return (await c.request('router.state', {})).current?.display === display || undefined;
        }, 30000);
      };
      const added = [];
      try {
        await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
        await go('/', '/');
        const home = await c.request('design.setImage', { everyScreen: false, path: image });
        added.push(home.key);
        assert.strictEqual(home.key, '/');
        assert.ok(fs.existsSync(path.join(folder, home.file)), home.file);
        assert.strictEqual((await waitFor('the design of Home', async () => (await shown())?.key === '/' && shown(), 5000)).file, home.file);
        await c.request('design.setMode', { mode: 'DIFFERENCE' });
        assert.strictEqual((await shown()).mode, 'DIFFERENCE');
        await go('/explore', '/explore');
        await waitFor('no design on Explore', async () => (await shown()) === undefined || (await shown()) === null, 5000);
        const every = await c.request('design.setImage', { everyScreen: true, path: image });
        added.push(every.key);
        assert.strictEqual((await waitFor('the design of every screen', async () => (await shown())?.key === '*' && shown(), 5000)).file, every.file);
        await go('/', '/');
        await waitFor('Home\'s own design again', async () => (await shown())?.key === '/' || undefined, 5000);
        await c.request('design.setVisible', { visible: false });
        assert.ok(!(await shown()), 'hidden, yet shown');
        await c.request('design.setVisible', { visible: true });
        const data = await c.request('design.image', { file: home.file });
        assert.ok(data.imageBase64.length > 100);
        await c.request('design.remove', { key: '/' });
        assert.ok(!fs.existsSync(path.join(folder, home.file)), 'the removed design\'s file is still there');
        await waitFor('every screen\'s design on Home', async () => (await shown())?.key === '*' || undefined, 5000);
        console.log(`      ${home.file}, then ${every.file}; kept in ${path.relative(api.app.root, index)}`);
      } finally {
        for (const key of added) await c.request('design.remove', { key }).catch(() => undefined);
        await c.request('design.setMode', { mode: original.mode }).catch(() => undefined);
        await c.request('design.setOpacity', { opacity: original.opacity }).catch(() => undefined);
        await c.request('design.setVisible', { visible: original.visible }).catch(() => undefined);
        if (before !== undefined) fs.writeFileSync(index, before);
      }
    });

    // docs/vscode/inspect/animations.md, acceptance 1 to 5: the clock is Reanimated's on the device (its answers come
    // from the UI runtime), the scale is read back from the emulator, the touch areas from the app.
    check('slows, pauses and steps Reanimated, keeps the speed after a reload, and lists the touch areas', async () => {
      const c = daemon.connection;
      const { execFileSync } = require('node:child_process');
      const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(require('node:os').homedir(), 'Library/Android/sdk');
      const adb = (...args) => execFileSync(path.join(sdk, 'platform-tools', 'adb'), args, { encoding: 'utf8' });
      // Dockside names an emulator by its AVD; adb by its serial.
      const serial = () => adb('devices').split('\n').map((l) => l.split('\t')[0]).filter((s) => s.startsWith('emulator-'))
        .find((s) => adb('-s', s, 'emu', 'avd', 'name').split('\n')[0].trim() === e2eDevice) ?? e2eDevice;
      const scale = () => adb('-s', serial(), 'shell', 'settings', 'get', 'global', 'animator_duration_scale').trim();
      try {
        await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
        await c.request('router.open', { target: '/' });
        await vscode.commands.executeCommand('dockside.animations.setSlowNative', true);
        const slow = await waitFor('the clock at ¼×', async () => {
          const r = await c.request('animation.setSpeed', { speed: 0.25 });
          return !r.error && r;
        }, 20000);
        assert.strictEqual(slow.speed, 0.25);
        if (device.platform === 'android') await waitFor('the animation scale at 4', () => Number(scale()) === 4 || undefined, 5000);
        const paused = await c.request('animation.setPaused', { paused: true });
        assert.ok(paused.paused && !paused.error, JSON.stringify(paused));
        const stepped = await c.request('animation.step', { frames: 10 });
        assert.ok(stepped.paused && !stepped.error && stepped.speed === 0.25, JSON.stringify(stepped));
        const running = await c.request('animation.setPaused', { paused: false });
        assert.ok(!running.paused && running.speed === 0.25, JSON.stringify(running));
        // A reload starts a new UI runtime: the speed is put back 1.5 s after the app connects again.
        assert.ok((await c.request('run.reload', {})).delivered, 'Reload was not delivered');
        await new Promise((r) => setTimeout(r, 2000));
        await waitFor('the app to connect again', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
        await new Promise((r) => setTimeout(r, 2500));
        const after = (await c.request('animation.state', {})).clock;
        assert.ok(after.speed === 0.25 && !after.error, JSON.stringify(after));

        await c.request('touchAreas.setShown', { on: true });
        const areas = await waitFor('the tab bar\'s touch areas', async () => {
          const t = (await c.request('animation.state', {})).touchAreas;
          return t.shown && t.areas.length >= 4 && t;
        }, 20000);
        assert.strictEqual(areas.minimum, device.platform === 'android' ? 48 : 44);
        for (const a of areas.areas) assert.ok(a.width > 0 && a.hit.width >= a.frame.width, JSON.stringify(a));
        await c.request('touchAreas.select', { id: areas.areas[0].id });
        const opened = await c.request('touchAreas.open', { id: areas.areas[0].id });
        assert.ok(opened.opened || opened.message, JSON.stringify(opened));
        const kinds = [...new Set(areas.areas.map((a) => a.kind))].join(', ');
        console.log(`      ${areas.areas.length} touch areas (${kinds}); open: ${opened.opened ? 'opened' : opened.message}`);
        const normal = await c.request('animation.reset', {});
        assert.ok(normal.speed === 1 && !normal.paused, JSON.stringify(normal));
        if (device.platform === 'android') await waitFor('the animation scale at 1', () => Number(scale()) === 1 || undefined, 5000);
      } finally {
        await c.request('touchAreas.select', {}).catch(() => undefined);
        await c.request('touchAreas.setShown', { on: false }).catch(() => undefined);
        await c.request('animation.reset', {}).catch(() => undefined);
      }
    });

    // docs/vscode/understand/timeline.md, acceptance 1, 2, 3 and 5: a tap and a route change are captured with the
    // replay, a frame reads back as JPEG, and a CPU recording's calls come with the next capture.
    check('captures the replay and the events, and the JS calls of a CPU recording', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await c.request('router.open', { target: '/' });
      // A tap on an empty spot near the top, through the request the device view and agents use.
      for (const phase of ['down', 'up']) await c.request('device.touch', { phase, points: [{ x: 0.5, y: 0.3 }] });
      await c.request('router.open', { target: '/explore' });
      await waitFor('the app at /explore', async () => (await c.request('router.state', {})).current?.display === '/explore', 20000);
      await new Promise((r) => setTimeout(r, 1500));
      await vscode.commands.executeCommand('dockside.captureTimeline');
      const capture = (await c.request('timeline.current', {})).capture;
      assert.ok(capture, 'no capture');
      const titles = (lane) => capture.events.filter((e) => e.lane === lane).map((e) => e.title);
      assert.ok(titles('input').some((t) => t.startsWith('Tap (0.50, 0.30)')), JSON.stringify(titles('input')));
      assert.ok(titles('route').some((t) => t.includes('/explore')), JSON.stringify(titles('route')));
      assert.ok(capture.frames.length > 10, `${capture.frames.length} frames`);
      const frame = await c.request('timeline.frame', { captureId: capture.captureId, index: capture.frames.length - 1 });
      assert.ok(frame.jpegBase64.startsWith('/9j/'), 'not a JPEG');
      const { text } = await c.request('timeline.events', { from: capture.start, to: capture.end });
      assert.ok(/Input\tTap/.test(text), text.slice(0, 400));

      const started = await c.request('cpu.start', {});
      assert.ok(started.ok, JSON.stringify(started));
      await c.request('router.open', { target: '/' });
      await new Promise((r) => setTimeout(r, 2000));
      // Run again while recording: Stop and Capture.
      await vscode.commands.executeCommand('dockside.recordTimelineWithCpuProfile');
      const profiled = (await c.request('timeline.current', {})).capture;
      assert.ok(!(await c.request('cpu.getState', {})).recording, 'still recording');
      assert.ok(profiled.cpu && profiled.cpu.spans.length > 0, 'no CPU calls in the capture');
      const kinds = new Set(profiled.cpu.spans.map((s) => profiled.cpu.frames[s.frame].kind));
      console.log(`      ${capture.events.length} events, ${capture.frames.length} frames; CPU ${profiled.cpu.spans.length} calls (${[...kinds].join(', ')})`);
    });

    // docs/vscode/understand/bug-report.md, acceptance 2 and 3: the capture saved as one HTML file, with no network
    // access, the replay frames embedded and the request details' credentials hidden.
    check('exports the capture as one self-contained HTML bug report', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await vscode.commands.executeCommand('dockside.captureTimeline');
      const capture = (await c.request('timeline.current', {})).capture;
      const { name } = await c.request('timeline.bugReportName', { captureId: capture.captureId });
      assert.ok(/^Bug report .+ \d{4}-\d{2}-\d{2} \d{2}\.\d{2}\.\d{2}\.html$/.test(name), name);
      const target = path.join(require('node:os').tmpdir(), `dockside-e2e-${Date.now()}`, name);
      const saved = await vscode.commands.executeCommand('dockside.exportBugReport', vscode.Uri.file(target));
      assert.strictEqual(saved, target);
      const html = fs.readFileSync(target, 'utf8');
      assert.ok(html.trimStart().startsWith('<!doctype html>'), html.slice(0, 80));
      assert.ok(!/<(script|link|img)[^>]+(src|href)="https?:/.test(html), 'the report loads something from the network');
      const frames = (html.match(/data:image\/jpeg;base64,/g) ?? []).length;
      assert.ok(frames > 0, 'no frames in the report');
      assert.ok(!/Bearer [A-Za-z0-9]/.test(html), 'a bearer token is in the report');
      console.log(`      ${name}: ${Math.round(html.length / 1024)} KB, ${frames} frames, ${capture.events.length} events`);
      fs.rmSync(path.dirname(target), { recursive: true, force: true });
    });

    // docs/vscode/understand/cpu-profiler.md, acceptance 1, 2 and 4: the JS thread profiled on the PerfLab (SlowList
    // blocks it every 1.5 s in busy()), its saved file opened again as the same profile, and busy() opened in the editor.
    check('profiles the JS thread, finds busy() in dev-lab.tsx and opens the saved profile again', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await c.request('router.open', { target: '/dev-lab' });
      const { profile, error } = await c.request('cpu.profileFor', { millis: 4000 });
      assert.ok(profile, error);
      assert.ok(profile.durationMs > 3000 && profile.durationMs < 8000, `${profile.durationMs} ms`);
      assert.strictEqual(profile.nodes[0].parent, -1);
      assert.ok(profile.nodes.slice(1).every((n, i) => n.parent >= 0 && n.parent <= i), 'a node comes before its parent');
      assert.ok(profile.file && fs.existsSync(profile.file), profile.file);
      const lab = path.join(api.app.root, 'src', 'app', 'dev-lab.tsx');
      const busy = profile.functions.find((f) => profile.frames[f.frame].name === 'busy');
      assert.ok(busy, profile.functions.slice(0, 8).map((f) => profile.frames[f.frame].label).join(', '));
      const frame = profile.frames[busy.frame];
      assert.strictEqual(frame.file, lab);
      assert.strictEqual(frame.kind, 'ours');
      // Each render spins 120 ms, much of it in Date.now(): its callee.
      assert.ok(busy.totalMs >= 100, `busy() ${busy.totalMs} ms`);
      await vscode.commands.executeCommand('dockside.openSource', frame.file, frame.line, frame.column);
      await waitFor('dev-lab.tsx in the editor', async () => vscode.window.activeTextEditor?.document.uri.fsPath === lab || undefined, 10000);
      const loaded = await vscode.commands.executeCommand('dockside.openCpuProfile', vscode.Uri.file(profile.file));
      assert.strictEqual(loaded.profile.file, profile.file);
      assert.strictEqual(loaded.profile.nodes.length, profile.nodes.length);
      assert.strictEqual((await c.request('cpu.current', {})).profile.functions[0].selfMs, loaded.profile.functions[0].selfMs);
      console.log(`      ${(profile.durationMs / 1000).toFixed(1)} s, busy ${Math.round(profile.busyMs)} ms, ${profile.nodes.length} nodes over ${profile.frames.length} functions; busy() ${busy.selfMs.toFixed(0)} ms self, ${busy.totalMs.toFixed(0)} ms total at ${frame.where}`);
    });

    // docs/vscode/understand/recording.md, acceptance 1, 2, 3 and 5: a screenshot saved upright and copied, a
    // recording an agent starts that the side bar's closing does not stop, stopped from the palette, and the replay.
    check('saves a screenshot, a recording an agent started and the instant replay', async () => {
      const c = daemon.connection;
      await waitFor('frames', async () => (await c.request('device.getState', {})).session?.state === 'streaming', 60000);
      const os = require('node:os');
      const made = [];
      try {
        const shot = await vscode.commands.executeCommand('dockside.screenshot');
        assert.ok(shot, 'no screenshot');
        made.push(shot);
        assert.strictEqual(path.dirname(shot), path.join(os.homedir(), 'Pictures', 'Dockside'));
        assert.ok(/^Screenshot .+ \d{4}-\d{2}-\d{2} at \d{2}\.\d{2}\.\d{2}\.png$/.test(path.basename(shot)), shot);
        const png = fs.readFileSync(shot);
        assert.strictEqual(png.subarray(1, 4).toString(), 'PNG');
        const [width, height] = [png.readUInt32BE(16), png.readUInt32BE(20)];
        // Upright as the screen is held: the same way round as the newest replay frame, which core turns upright.
        await vscode.commands.executeCommand('dockside.captureTimeline');
        const capture = (await c.request('timeline.current', {})).capture;
        const last = await c.request('timeline.frame', { captureId: capture.captureId, index: capture.frames.length - 1 });
        const shown = jpegSize(Buffer.from(last.jpegBase64, 'base64'));
        assert.strictEqual(height > width, shown.height > shown.width, `screenshot ${width}×${height}, screen ${shown.width}×${shown.height}`);

        // As an agent's rn_record: started on the daemon, not through the command.
        const started = await c.request('recording.start', {});
        assert.ok(started.ok, JSON.stringify(started));
        assert.ok((await c.request('recording.getState', {})).recording, 'not recording');
        await c.request('router.open', { target: '/explore' });
        await new Promise((r) => setTimeout(r, 1500));
        await vscode.commands.executeCommand('workbench.action.closeAuxiliaryBar');
        await c.request('router.open', { target: '/' });
        await new Promise((r) => setTimeout(r, 2500));
        await vscode.commands.executeCommand('dockside.showDevice');
        const video = await vscode.commands.executeCommand('dockside.stopScreenRecording');
        assert.ok(video, 'no recording');
        made.push(video);
        assert.ok(!(await c.request('recording.getState', {})).recording, 'still recording');
        assert.strictEqual(path.dirname(video), path.join(os.homedir(), 'Movies', 'Dockside'));
        const seconds = mp4Seconds(fs.readFileSync(video));
        assert.ok(seconds > 3, `the recording lasts ${seconds} s`);

        const replay = await vscode.commands.executeCommand('dockside.saveReplay');
        assert.ok(replay, 'no replay');
        made.push(replay);
        assert.ok(path.basename(replay).startsWith('Replay '), replay);
        const replaySeconds = mp4Seconds(fs.readFileSync(replay));
        assert.ok(replaySeconds > 2 && replaySeconds <= 31, `the replay lasts ${replaySeconds} s`);
        console.log(`      ${path.basename(shot)} ${width}×${height} (screen ${shown.width}×${shown.height}); recording ${seconds.toFixed(1)} s; replay ${replaySeconds.toFixed(1)} s`);
      } finally {
        for (const file of made) fs.rmSync(file, { force: true });
      }
    });

    // docs/vscode/understand/performance.md, acceptance 1 to 5: PerfLab's stalls in the charts and Slow commits,
    // ProfileLab's renders and why, LeakLab's items in the heap, the launches timed, and the re-render outlines.
    check('records PerfLab, profiles ProfileLab, finds what LeakLab keeps, times the launches and outlines re-renders', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      const lab = path.join(api.app.root, 'src', 'app', 'dev-lab.tsx');
      const points = [], slow = [], outlines = [];
      const subs = [
        c.on('perf/points', (e) => points.push(...e.points)),
        c.on('perf/slow', (e) => slow.push(...e.commits)),
        c.on('renders/outlines', (e) => outlines.push(...e.items)),
      ];
      try {
        // 1: PerfLab re-renders SlowList (120 ms) every 1.5 s.
        await c.request('router.open', { target: '/dev-lab' });
        await vscode.commands.executeCommand('dockside.startPerformanceRecording');
        await waitFor('points and a slow SlowList commit', async () =>
          points.filter((p) => p.jsFps != null).length >= 4 && slow.some((s) => s.components.some((x) => x.name === 'SlowList')) || undefined, 30000);
        await waitFor('the app process sampled', async () => points.some((p) => p.cpu != null && p.memoryMb != null) || undefined, 15000);
        if (device.platform === 'android') await waitFor('UI frames', async () => points.some((p) => p.uiFps != null) || undefined, 15000);
        const longest = Math.max(...points.map((p) => p.longestFrameMs ?? 0));
        assert.ok(longest >= 100, `longest JS frame ${longest} ms`);
        const commit = slow.find((s) => s.components.some((x) => x.name === 'SlowList'));
        const component = commit.components.find((x) => x.name === 'SlowList');
        assert.ok(component.ms >= 100, `SlowList ${component.ms} ms`);
        const opened = await c.request('perf.openSite', { site: component.site, name: component.name });
        assert.ok(opened.opened, opened.error);
        await waitFor('dev-lab.tsx in the editor', async () => vscode.window.activeTextEditor?.document.uri.fsPath === lab || undefined, 10000);
        await vscode.commands.executeCommand('dockside.stopPerformanceRecording');
        assert.strictEqual((await c.request('perf.snapshot', {})).running, false);
        const last = points[points.length - 1];
        console.log(`      ${points.length} points, longest JS frame ${Math.round(longest)} ms, ${slow.length} slow commits (SlowList ${component.ms.toFixed(1)} ms); last: ${last.jsFps} JS fps, ${last.uiFps?.toFixed(0) ?? '–'} UI fps, CPU ${last.cpu?.toFixed(0)}%, ${last.memoryMb?.toFixed(0)} MB, heap ${last.heapMb?.toFixed(1)} MB`);
        await vscode.commands.executeCommand('dockside.clearPerformance');
        assert.strictEqual((await c.request('perf.snapshot', {})).points.length, 0);

        // 2 and 5: ProfileLab ticks its counter every second.
        const previews = await waitFor('the labs in the previews', async () => {
          const r = await c.request('preview.list', {});
          return r.previews.some((p) => p.title === 'ProfileLab') && r.previews.some((p) => p.title === 'LeakLab') ? r.previews : undefined;
        }, 20000);
        const show = async (title) => {
          const shown = await c.request('preview.show', { id: previews.find((p) => p.title === title).id });
          assert.ok(shown.shown, shown.message);
          await waitFor(`${title} shown`, async () => (await c.request('preview.getOpen', {})).preview?.title === title || undefined, 15000);
        };
        await show('ProfileLab');
        await new Promise((r) => setTimeout(r, 1500));
        assert.strictEqual(await vscode.commands.executeCommand('dockside.profileRenders'), true);
        await new Promise((r) => setTimeout(r, 3500));
        const { profile } = await vscode.commands.executeCommand('dockside.stopRenderProfile');
        assert.ok(profile, 'no render profile');
        const reasons = (name) => profile.components.find((x) => x.name === name)?.reasons ?? {};
        const named = profile.components.map((x) => `${x.name} ${x.renders} (${Object.keys(x.reasons).join(', ')})`).join('; ');
        assert.ok(Object.keys(reasons('Counter')).some((r) => r.startsWith('props: count')), named);
        assert.ok(Object.keys(reasons('Label')).some((r) => r.includes('new object, same value')), named);
        assert.ok(Object.keys(reasons('Clock')).some((r) => r.startsWith('hook')), named);
        assert.ok(!profile.components.some((x) => x.name === 'Footer'), named);
        console.log(`      ${profile.commits} commits in ${profile.seconds.toFixed(1)} s: ${named}`);
        await vscode.commands.executeCommand('dockside.toggleRenderOutlines', true);
        // One outline per box: Counter and the Text inside it share one, so the name may be either.
        await waitFor('re-renders outlined on the screen', async () => outlines.some((o) => o.width > 0 && o.height > 0 && o.x >= 0 && o.x + o.width <= 1.001 && o.y + o.height <= 1.001) || undefined, 10000);
        console.log(`      outlined: ${[...new Set(outlines.map((o) => `${o.name} ×${o.count}`))].slice(0, 8).join(', ')}`);
        await vscode.commands.executeCommand('dockside.toggleRenderOutlines', false);
        assert.strictEqual((await c.request('perf.snapshot', {})).outlines, false);

        // 3: each LeakLab mount keeps 500 LeakedItems.
        assert.strictEqual(await vscode.commands.executeCommand('dockside.takeHeapBaseline'), true);
        for (let i = 0; i < 3; i++) {
          await show('LeakLab');
          await show('ProfileLab');
        }
        const compared = await vscode.commands.executeCommand('dockside.compareHeap');
        assert.ok(compared.growth, compared.error);
        const leaked = compared.growth.find((g) => g.group === 'LeakedItem');
        assert.ok(leaked, compared.growth.slice(0, 8).map((g) => `${g.group} +${g.count}`).join(', '));
        assert.ok(leaked.count >= 1500, `${leaked.count} LeakedItem`);
        console.log(`      LeakedItem +${leaked.count} (${Math.round(leaked.bytes / 1024)} KB), held by ${leaked.path?.join(' → ')}, kept at ${leaked.site ? `${path.basename(leaked.site.file)}:${leaked.site.line}` : 'no site'}`);
        console.log(`      heap: ${compared.summary}`);
        assert.ok(leaked.site, 'no function keeps the LeakedItems');
        assert.strictEqual(leaked.site.file, lab);
        await c.request('preview.close', {});

        // 4: each launch from VS Code is timed; the second is compared with the first.
        let ours = (await c.request('startup.list', {})).runs.filter((r) => r.device === device.name);
        if (ours.length < 2) {
          const timed = new Promise((resolve) => { const o = c.on('startup/run', (r) => { o.dispose(); resolve(r); }); });
          await vscode.commands.executeCommand('dockside.run');
          await Promise.race([timed, new Promise((_, reject) => setTimeout(() => reject(new Error('the launch was not timed')), 5 * 60000))]);
          ours = (await c.request('startup.list', {})).runs.filter((r) => r.device === device.name);
        }
        assert.ok(ours.length >= 2, JSON.stringify(ours));
        const newest = ours[ours.length - 1];
        assert.ok(newest.bundleMs != null && newest.screenMs != null, JSON.stringify(newest));
        assert.ok(newest.ratio != null, 'the second run is compared with the first');
        console.log(`      ${ours.length} launches; last ${newest.totalMs ?? '–'} ms (native ${newest.nativeMs ?? '–'}, bundle ${newest.bundleMs}, screen ${newest.screenMs}), ratio ${newest.ratio.toFixed(2)}`);
      } finally {
        subs.forEach((s) => s.dispose());
        await c.request('perf.stop', {}).catch(() => undefined);
        await c.request('renders.setOutlines', { on: false }).catch(() => undefined);
        await c.request('preview.close', {}).catch(() => undefined);
      }
    });

    // docs/vscode/understand/state.md, acceptance 1 to 5: StateLab's four stores, a Redux change, time travel on the
    // Zustand cart and the React Query refetch. The tab's drawing is checked by hand.
    check('finds StateLab\'s stores, tells what an action changed, jumps back and refetches a query', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      const previews = await waitFor('StateLab in the previews', async () => {
        const r = await c.request('preview.list', {});
        return r.previews.some((p) => p.title === 'StateLab') ? r.previews : undefined;
      }, 20000);
      try {
        const shown = await c.request('preview.show', { id: previews.find((p) => p.title === 'StateLab').id });
        assert.ok(shown.shown, shown.message);
        // 1 and 2: the four kinds, with StateLab's three rounds of changes.
        const of = (sources, kind) => sources.find((s) => s.kind === kind);
        const sources = await waitFor('the four stores and their changes', async () => {
          const r = await c.request('state.list', {});
          if (!r.sources) return undefined;
          const counted = (kind) => of(r.sources, kind)?.history.filter((e) => e.changeCount > 0).length ?? 0;
          return ['zustand', 'redux', 'jotai', 'react-query'].every((k) => of(r.sources, k)) && counted('zustand') >= 3 && counted('redux') >= 3 ? r.sources : undefined;
        }, 30000);
        console.log(`      ${sources.map((s) => `${s.name} (${s.kind}, ${s.history.length} entries${s.canJump ? ', can jump' : ''})`).join('; ')}`);

        // 3: an increment changes counter.value by one.
        const redux = of(sources, 'redux');
        const increment = redux.history.find((e) => e.label === 'counter/increment' && e.changes.some((ch) => ch.pathText === 'counter.value'));
        assert.ok(increment, JSON.stringify(redux.history.map((e) => e.label)));
        const change = increment.changes.find((ch) => ch.pathText === 'counter.value');
        assert.strictEqual(change.kind, 'changed');
        assert.strictEqual(change.after, change.before + 1, JSON.stringify(change));
        assert.deepStrictEqual(change.path, ['counter', 'value']);

        // 4: the cart back to an earlier count, through the command (as the log's context menu runs it).
        const cart = of(sources, 'zustand');
        assert.ok(cart.canJump);
        const items = (state) => JSON.parse(state).items;
        const earlier = cart.history.find((e) => e.changeCount > 0);
        const then = items((await c.request('state.stateAt', { id: cart.id, seq: earlier.seq })).json);
        assert.ok(then < items(cart.state), `${then} then, ${items(cart.state)} now`);
        await vscode.commands.executeCommand('dockside.jumpToState', { id: cart.id, seq: earlier.seq });
        await waitFor(`the cart back to ${then}`, async () => {
          const r = await c.request('state.list', {});
          return items(of(r.sources, 'zustand').state) === then || undefined;
        }, 10000);
        // A Redux store made without Dockside's hook says how to get time travel.
        if (!redux.canJump) assert.match((await c.request('state.jump', { id: redux.id, seq: increment.seq })).error, /reload JavaScript/);

        // 5: the profile query refetched; a key that is not JSON is refused.
        const rq = of(sources, 'react-query');
        const before = rq.history.length;
        const refetched = await c.request('state.query', { id: rq.id, action: 'refetch', key: '["profile"]' });
        assert.ok(refetched.ok, refetched.error);
        await waitFor('the refetch in the query log', async () => {
          const r = await c.request('state.list', {});
          return of(r.sources, 'react-query').history.length > before || undefined;
        }, 10000);
        assert.match((await c.request('state.query', { id: rq.id, action: 'invalidate', key: '[profile' })).error, /not JSON/);
        console.log(`      counter.value ${change.before} → ${change.after}; cart back to ${then}; refetch logged`);
      } finally {
        await c.request('preview.close', {}).catch(() => undefined);
      }
    });

    // docs/vscode/understand/storage.md, acceptance 1, 3, 4 and 5 on StorageLab's values: the stores and database
    // found, a JSON value edited in an editor tab and saved back compact, a key added and removed, a SecureStore key
    // looked up, and SQL. The tab's drawing is checked by hand.
    check('finds StorageLab\'s stores, edits a value in an editor, and runs SQL on its database', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      const previews = await waitFor('StorageLab in the previews', async () => {
        const r = await c.request('preview.list', {});
        return r.previews.some((p) => p.title === 'StorageLab') ? r.previews : undefined;
      }, 20000);
      try {
        const shown = await c.request('preview.show', { id: previews.find((p) => p.title === 'StorageLab').id });
        assert.ok(shown.shown, shown.message);
        const store = (r, kind, id) => r.stores.find((s) => s.kind === kind && (id === undefined || s.id === id));
        const value = (r, kind, key, id) => store(r, kind, id)?.entries.find((e) => e.key === key)?.value;
        // 1: Async Storage, the MMKV stores (the "cache" one found from the device's folder) and the lab's database.
        const found = await waitFor('StorageLab\'s values', async () => {
          const r = await c.request('storage.list', {});
          return r.stores && value(r, 'asyncStorage', 'user') && store(r, 'mmkv', 'cache') && r.databases.includes('lab.db') ? r : undefined;
        }, 30000);
        console.log(`      ${found.stores.map((s) => `${s.label} (${s.entries.length})`).join('; ')}; databases ${found.databases.join(', ')}`);
        assert.strictEqual(store(found, 'mmkv', 'mmkv.default').entries.find((e) => e.key === 'launches').type, 'number');
        assert.strictEqual(value(found, 'mmkv', 'feed', 'cache'), '[1,2,3]');

        // 3: the user opened in an editor tab, indented; a change saved goes back compact, as the app wrote it.
        await c.request('storage.set', { kind: 'asyncStorage', key: 'user', value: JSON.stringify({ name: 'Ada', plan: 'pro' }) });
        await vscode.commands.executeCommand('dockside.editStorageValue', { kind: 'asyncStorage', key: 'user', label: 'Async Storage' });
        const doc = await waitFor('the value in an editor', () => vscode.workspace.textDocuments.find((d) => d.uri.scheme === 'dockside-storage'), 10000);
        assert.strictEqual(doc.languageId, 'json');
        assert.strictEqual(doc.getText(), '{\n  "name": "Ada",\n  "plan": "pro"\n}');
        const edit = new vscode.WorkspaceEdit();
        const at = doc.getText().indexOf('"pro"');
        edit.replace(doc.uri, new vscode.Range(doc.positionAt(at), doc.positionAt(at + 5)), '"team"');
        assert.ok(await vscode.workspace.applyEdit(edit));
        assert.ok(await doc.save(), 'the value was not saved');
        const saved = await c.request('storage.list', {});
        assert.strictEqual(value(saved, 'asyncStorage', 'user'), '{"name":"Ada","plan":"team"}');
        // JSON that no longer parses is refused.
        await assert.rejects(() => vscode.workspace.fs.writeFile(doc.uri, Buffer.from('{"name":')), /no longer valid JSON/);
        await vscode.commands.executeCommand('workbench.action.closeActiveEditor');

        // 4: a key added and removed; a SecureStore key the app stored, looked up by name.
        assert.ok((await c.request('storage.set', { kind: 'asyncStorage', key: 'dockside.e2e', value: 'x' })).ok);
        assert.strictEqual(value(await c.request('storage.list', {}), 'asyncStorage', 'dockside.e2e'), 'x');
        assert.ok((await c.request('storage.set', { kind: 'asyncStorage', key: 'dockside.e2e' })).ok);
        assert.strictEqual(value(await c.request('storage.list', {}), 'asyncStorage', 'dockside.e2e'), undefined);
        assert.ok((await c.request('storage.watchSecureKey', { key: 'token' })).ok);
        assert.strictEqual(value(await c.request('storage.list', {}), 'secureStore', 'token'), 'secret-123');

        // 5: the database's tables, a table's rows, a write, and an error.
        const tables = await c.request('storage.query', { db: 'lab.db', sql: "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY name" });
        assert.ok(tables.rows.some((r) => r[0] === 'notes'), JSON.stringify(tables));
        const notes = await c.request('storage.query', { db: 'lab.db', sql: 'SELECT * FROM "notes" LIMIT 100' });
        assert.deepStrictEqual(notes.columns, ['id', 'text']);
        assert.strictEqual(notes.rows.length, 2);
        const changed = await c.request('storage.query', { db: 'lab.db', sql: "UPDATE notes SET text = 'Buy oat milk' WHERE text = 'Buy milk'" });
        assert.strictEqual(changed.changes, 1);
        assert.match((await c.request('storage.query', { db: 'lab.db', sql: 'SELECT * FROM nope' })).error, /^SQL error: /);
        // The app's files: the folders, and a copy of a file that keeps its bytes.
        const top = await c.request('storage.files', {});
        assert.ok(top.files?.some((f) => f.folder && (f.path === 'Documents' || f.path === 'files')), JSON.stringify(top));
        const dir = top.files.some((f) => f.path === 'databases') ? 'files/SQLite' : 'Documents/SQLite';
        const lab = (await c.request('storage.files', { path: dir })).files.find((f) => f.path === `${dir}/lab.db`);
        assert.ok(lab && !lab.folder && lab.size > 0, JSON.stringify(lab));
        const copied = await c.request('storage.copyFile', { path: lab.path, source: top.source });
        assert.ok(copied.path, copied.error);
        const bytes = require('node:fs').readFileSync(copied.path);
        assert.strictEqual(bytes.subarray(0, 15).toString(), 'SQLite format 3');
        assert.strictEqual(bytes.length, lab.size);
        assert.match((await c.request('storage.copyFile', { path: lab.path, source: 'another/app' })).error, /listed for another device or app/);
        assert.match((await c.request('storage.files', { path: '../..' })).error, /not a path in the app's folder/);
        console.log(`      user saved compact; token found; notes ${notes.rows.length} rows, 1 changed`);
      } finally {
        await c.request('preview.close', {}).catch(() => undefined);
      }
    });

    // docs/vscode/understand/app-tab.md, acceptance 1 to 6: the shop's commands and panels (src/shop/dev-tools.ts),
    // a command run with typed arguments, a panel read again, the registering line opened, the palette flow, and the
    // Timeline's App lane. The tab's drawing is checked by hand.
    check('lists the shop\'s commands and panels, runs one from the palette, and opens where it was registered', async () => {
      const c = daemon.connection;
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await c.request('router.open', { target: '/shop' });
      const since = Date.now();
      // 1: the commands and panels with their descriptions (they register when the shop's layout loads).
      const tools = await waitFor('the shop\'s commands', async () => {
        const r = await c.request('appTools.list', {});
        return r.commands?.some((x) => x.name === 'Fill the cart') && r.panels?.some((x) => x.name === 'Launches') ? r : undefined;
      }, 30000);
      for (const name of ['Fill the cart', 'Empty the cart', 'Set favourites']) assert.ok(tools.commands.some((x) => x.name === name), name);
      for (const name of ['Cart', 'Orders', 'Launches']) assert.ok(tools.panels.some((x) => x.name === name), name);
      const fill = tools.commands.find((x) => x.name === 'Fill the cart');
      assert.match(fill.description, /^Adds test items/);
      // 2: the form's defaults; a run with them; a value that is not a number refused.
      assert.deepStrictEqual(fill.args.map((a) => [a.name, a.type, a.default]), [['items', 'number', '3'], ['price', 'number', '4.5']]);
      await c.request('appTools.run', { name: 'Empty the cart', args: {} });
      const filled = await c.request('appTools.run', { name: 'Fill the cart', args: { items: '3', price: '' } });
      assert.ok(filled.ok, filled.error);
      assert.deepStrictEqual(JSON.parse(filled.value), { lines: 3, total: 13.5 });
      assert.strictEqual((await c.request('appTools.run', { name: 'Fill the cart', args: { items: 'abc' } })).error, 'items must be a number.');
      // 3: the Cart panel read again after Empty the cart.
      assert.strictEqual(JSON.parse((await c.request('appTools.read', { name: 'Cart' })).value).count, 3);
      const emptied = await c.request('appTools.run', { name: 'Empty the cart', args: {} });
      assert.strictEqual(JSON.parse(emptied.value), 'The cart is empty.');
      assert.strictEqual(JSON.parse((await c.request('appTools.read', { name: 'Cart' })).value).count, 0);
      // 4: Orders opens src/shop/dev-tools.ts at its panel( line.
      const orders = tools.panels.find((x) => x.name === 'Orders');
      assert.ok(orders.location, 'Orders has no location');
      assert.ok(orders.location.file.endsWith(path.join('src', 'shop', 'dev-tools.ts')), orders.location.file);
      const source = fs.readFileSync(orders.location.file, 'utf8').split('\n');
      assert.match(source[orders.location.line - 1], /panel\('Orders'/);
      await vscode.commands.executeCommand('dockside.openSource', orders.location.file, orders.location.line, orders.location.column);
      const editor = await waitFor('dev-tools.ts in an editor', () => vscode.window.activeTextEditor?.document.uri.fsPath === orders.location.file ? vscode.window.activeTextEditor : undefined, 10000);
      assert.strictEqual(editor.selection.active.line, orders.location.line - 1);
      await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
      // 5: Command Palette → Run App Command → Set favourites with 1,2: the tab runs it with what was typed.
      const { showQuickPick, showInputBox } = vscode.window;
      vscode.window.showQuickPick = async (items) => (await items).find((i) => i.label === 'Set favourites');
      vscode.window.showInputBox = async (o) => (o.value === '1,2,3' ? '1,2' : undefined);
      try {
        await vscode.commands.executeCommand('dockside.runAppCommand');
      } finally {
        Object.assign(vscode.window, { showQuickPick, showInputBox });
      }
      // 6: the runs on the Timeline's App lane, the palette's with its arguments.
      const notes = await waitFor('the palette\'s run on the App lane', async () => {
        const { events } = await c.request('timeline.events', { from: since, details: true });
        const app = events.filter((e) => e.lane.toLowerCase() === 'app');
        return app.some((e) => e.title === 'Command: Set favourites') ? app : undefined;
      }, 20000);
      assert.ok(notes.some((e) => e.title === 'Command: Fill the cart'), JSON.stringify(notes.map((e) => e.title)));
      assert.match(notes.find((e) => e.title === 'Command: Set favourites').detail ?? '', /"ids":"1,2"/);
      console.log(`      ${tools.commands.length} commands, ${tools.panels.length} panels; cart 3 → 0; Orders at line ${orders.location.line}; App lane: ${notes.map((e) => e.title).join(', ')}`);
    });

    // docs/vscode/run-debug/mirror-and-test-recording.md, acceptance 4 and 5: input sent as the device view sends it is
    // recorded, saved to .maestro/ through Stop Recording Test, and flows play through Dockside's input.
    check('records taps and typing as a Maestro flow, saves it to .maestro, and plays flows on the device', async () => {
      const c = daemon.connection;
      const pause = (ms) => new Promise((r) => setTimeout(r, ms));
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      await c.request('router.open', { target: '/explore' });
      await waitFor('the Explore screen', async () => (await c.request('router.state', {})).current?.display === '/explore' || undefined, 15000).catch(() => undefined);
      await pause(1500);
      const { dir } = await c.request('test.flowsDir', {});
      assert.ok(dir && dir.endsWith(path.join('expo-app', '.maestro')), `flows folder ${dir}`);
      const file = path.join(dir, 'vscode-check.yaml');
      const states = [];
      const sub = c.on('test/recording', (s) => states.push(s));
      try {
        // 4: two taps, typed text and an erase, as the webview sends them; the recorder names each tap by what is under it.
        await vscode.commands.executeCommand('dockside.recordTest');
        assert.ok((await c.request('test.getState', {})).recording, 'not recording');
        // The screen is read before the first tap, which is named from it.
        await pause(1500);
        // On iOS a row, opened and closed again: the link above it would put a browser over the app.
        for (const y of [0.445, 0.445]) {
          for (const phase of ['down', 'up']) await c.request('device.touch', { phase, points: [{ x: 0.5, y }] });
          await pause(900);
        }
        await c.request('device.key', { text: 'ab' });
        await c.request('device.key', { text: 'c' });
        await c.request('device.key', { key: 'backspace' });
        await waitFor('four steps', async () => ((await c.request('test.getState', {})).steps >= 4) || undefined, 10000);
        assert.ok(states.some((s) => s.recording && s.steps >= 1), JSON.stringify(states));
        const saved = await vscode.commands.executeCommand('dockside.stopRecordingTest', 'vscode-check');
        assert.strictEqual(saved, file);
        assert.strictEqual(vscode.window.activeTextEditor?.document.uri.fsPath, file);
        const yaml = fs.readFileSync(file, 'utf8');
        assert.match(yaml, /^appId: \S+$/m);
        assert.strictEqual((yaml.match(/^- tapOn:/gm) ?? []).length, 2, yaml);
        // By name, not by point; where the row is was only checked on an iPhone.
        if (/^[0-9A-F-]{36}$/.test(e2eDevice)) assert.ok(!yaml.includes('point:'), yaml);
        assert.match(yaml, /^- inputText: "abc"$/m);
        assert.match(yaml, /^- eraseText: 1$/m);
        assert.ok(!(await c.request('test.getState', {})).recording);
        await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
        // 5: a flow found by text plays and passes; one whose element is not on the screen fails at that step.
        await c.request('router.open', { target: '/explore' });
        await pause(1500);
        const progress = [];
        const sub2 = c.on('test/progress', (p) => progress.push(p.text));
        // The recording itself plays, by the names the platform gives, so that Maestro finds them as well.
        const replayed = await c.request('test.run', { yaml });
        assert.ok(replayed.passed && !replayed.log.some((l) => l.includes('Maestro only finds it as')), JSON.stringify(replayed));
        await c.request('router.open', { target: '/explore' });
        await pause(1500);
        const good = path.join(dir, 'vscode-run.yaml');
        fs.writeFileSync(good, 'appId: dev.dockside.examples.expoapp\n---\n- tapOn: "File-based routing"\n- tapOn: "File-based routing"\n');
        try {
          const passed = await vscode.commands.executeCommand('dockside.runTest', good);
          assert.ok(passed.passed, JSON.stringify(passed));
          assert.strictEqual(passed.log.length, 2);
          assert.ok(progress.some((t) => t.startsWith('Running vscode-run.yaml: 1.')), JSON.stringify(progress));
          const failed = await c.request('test.run', { yaml: 'appId: a\n---\n- tapOn: "Nothing called this"\n' });
          assert.ok(!failed.passed);
          assert.match(failed.log[failed.log.length - 1], /not found/);
          const unknown = await c.request('test.run', { yaml: 'appId: a\n---\n- tapOn: "File-based routing"\n- runFlow: other.yaml\n' });
          assert.ok(!unknown.passed);
          assert.match(unknown.log.join(), /^Nothing was played, because Dockside cannot play "runFlow: other\.yaml" \(line 4\)/);
          // The sample flow starts the app again and checks what it sends (from the network), which Maestro skips.
          const shop = await c.request('test.run', { file: path.join(dir, 'shop.yaml') });
          assert.ok(shop.passed && shop.log.some((l) => l.includes('assertRequest')), JSON.stringify(shop));
          console.log(`      recorded ${replayed.log.join(' | ')}; ran ${passed.log.join(' | ')}; failed ${failed.log[failed.log.length - 1]}`);
        } finally {
          sub2.dispose();
          fs.rmSync(good, { force: true });
        }
      } finally {
        sub.dispose();
        if ((await c.request('test.getState', {})).recording) await c.request('test.stopRecording', {});
        fs.rmSync(file, { force: true });
      }
    });

    // docs/vscode/ship/store-checks.md, acceptance 1-3: the checks read only the project, in the order and with the
    // summary the daemon gives, and a finding opens its file at the line. The ios and android folders are generated
    // (prebuild), so only what the example's config itself causes is asserted.
    check('runs the store checks on the project and opens a finding at its line', async () => {
      const c = daemon.connection;
      const seen = [];
      const off = c.on('release/storeChecks', (e) => seen.push(e));
      const result = await vscode.commands.executeCommand('dockside.runStoreChecks');
      assert.ok(result && !result.error, JSON.stringify(result?.error));
      await waitFor('the release/storeChecks event', async () => seen.length || undefined, 10000);
      off.dispose();
      assert.deepStrictEqual(seen.at(-1).findings, result.findings);
      assert.match(result.summary, /^\d+ errors?, \d+ warnings?, \d+ notes?, \d+ passed$/);
      const ranks = result.findings.map((f) => ['error', 'warning', 'info', 'ok'].indexOf(f.severity));
      assert.deepStrictEqual(ranks, [...ranks].sort((a, b) => a - b));
      const find = (title) => result.findings.find((f) => title.test(f.title));
      for (const title of [/^Release builds are signed with the debug key$/, /^CAMERA is never used$/, /^SYSTEM_ALERT_WINDOW in release builds$/, /^NSMotionUsageDescription: .* is too generic$/]) {
        assert.ok(find(title), `${title} in ${result.findings.map((f) => f.title).join(' | ')}`);
      }
      assert.deepStrictEqual(await c.request('release.getStoreChecks', {}), result);

      const camera = find(/^CAMERA is never used$/);
      assert.ok(camera.file.endsWith('AndroidManifest.xml') && camera.line > 0, JSON.stringify(camera));
      await vscode.commands.executeCommand('dockside.openFinding', camera.file, camera.line);
      const editor = vscode.window.activeTextEditor;
      assert.strictEqual(editor?.document.uri.fsPath, camera.file);
      assert.strictEqual(editor.selection.active.line, camera.line - 1);
      await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
    });

    // docs/vscode/ship/security-checks.md: the project's secrets, shortened, with the notes of what was skipped; the
    // lab key (AWS's documentation example) in dev-lab.tsx, from the code or, with the app running, from the bundle.
    check('runs the security checks and never sends a whole secret', async () => {
      const c = daemon.connection;
      const seen = [];
      const off = c.on('release/securityChecks', (e) => seen.push(e));
      const result = await vscode.commands.executeCommand('dockside.runSecurityChecks');
      assert.ok(result && !result.error, JSON.stringify(result?.error));
      await waitFor('the release/securityChecks event', async () => seen.length || undefined, 10000);
      off.dispose();
      assert.deepStrictEqual(seen.at(-1).findings, result.findings);
      assert.match(result.summary, /^\d+ errors?, \d+ warnings?, \d+ notes?, \d+ passed$/);
      const lab = result.findings.find((f) => f.area === 'Secrets' && f.file?.endsWith(path.join('src', 'app', 'dev-lab.tsx')));
      assert.ok(lab, result.findings.map((f) => `${f.title} ${f.file ?? ''}`).join(' | '));
      assert.ok(lab.line > 0 && lab.detail.startsWith('AKIAIO…'), JSON.stringify(lab));
      assert.ok(!JSON.stringify(result).includes('AKIAIOSFODNN7EXAMPLE'), 'a whole secret was sent');
      const running = (await c.request('run.getState', {})).run.state === 'launched';
      if (!running) assert.ok(result.notes.some((n) => n.startsWith('The app is not running')), JSON.stringify(result.notes));
      console.log(`      ${result.summary}; ${lab.title}${running ? '' : ' (app not running)'}`);
      assert.deepStrictEqual(await c.request('release.getSecurityChecks', {}), result);
    });

    // docs/vscode/ship/app-size.md: a built app (here a small simulator .app folder, measured by deflating its files),
    // read through Analyze App Size, then again after a rebuild: the second report is compared with the first.
    check('analyzes a built app and compares a rebuild with the previous report', async () => {
      const c = daemon.connection;
      const dir = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'dockside-size-'));
      const app = path.join(dir, 'Shop.app');
      fs.mkdirSync(path.join(app, 'Frameworks'), { recursive: true });
      fs.writeFileSync(path.join(app, 'Info.plist'), '<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>CFBundleShortVersionString</key><string>1.0</string><key>CFBundleExecutable</key><string>Shop</string></dict></plist>');
      fs.writeFileSync(path.join(app, 'Shop'), Buffer.alloc(50_000, 7));
      fs.writeFileSync(path.join(app, 'main.jsbundle'), 'var a = 1;\n'.repeat(2_000));
      // The reports join the project's iOS history: put it back afterwards, so Shop.app is not compared with a real build.
      const history = path.join(vscode.workspace.workspaceFolders[0].uri.fsPath, '.dockside', 'size', 'ios.json');
      const kept = fs.existsSync(history) ? fs.readFileSync(history) : undefined;
      try {
        const seen = [];
        const off = c.on('appSize/result', (e) => seen.push(e));
        const first = await vscode.commands.executeCommand('dockside.analyzeAppSize', app);
        assert.ok(first?.report && !first.error, JSON.stringify(first?.error));
        assert.strictEqual(first.report.kind, 'app');
        assert.ok(first.report.categories.some((cat) => cat.name === 'JavaScript bundle'), first.report.categories.map((cat) => cat.name).join(', '));
        fs.writeFileSync(path.join(app, 'main.jsbundle'), 'var a = 1;\n'.repeat(20_000));
        const later = new Date(Date.now() + 60_000);
        fs.utimesSync(app, later, later);
        const second = await vscode.commands.executeCommand('dockside.analyzeAppSizeAgain');
        await waitFor('the appSize/result events', async () => (seen.length >= 2 ? true : undefined), 10000);
        off.dispose();
        assert.ok(second?.previous, 'the rebuild is compared with the first report');
        assert.strictEqual(second.previous.compressed, first.report.compressed);
        assert.ok(second.report.compressed > first.report.compressed);
        assert.deepStrictEqual(seen.at(-1), second);
        const bad = await vscode.commands.executeCommand('dockside.analyzeAppSize', path.join(app, 'Info.plist'));
        assert.ok(!bad.report && /is not an APK, AAB, IPA, .app or .xcarchive/.test(bad.error), JSON.stringify(bad));
        console.log(`      ${first.report.kindLabel} ${first.report.compressed} B, then ${second.report.compressed} B`);
      } finally {
        fs.rmSync(dir, { recursive: true, force: true });
        if (kept) fs.writeFileSync(history, kept);
        else fs.rmSync(history, { force: true });
      }
    });

    // docs/vscode/ship/bundle-analysis.md: Analyze Bundle builds the running app's production bundle and sends its
    // packages, largest first; without the app it says to run it first. Either way the event and bundle.get agree.
    check('analyzes the production bundle, or says to run the app first', async () => {
      const c = daemon.connection;
      const seen = [];
      const offAnalysis = c.on('bundle/analysis', (e) => seen.push(e));
      const result = await vscode.commands.executeCommand('dockside.analyzeBundle');
      offAnalysis.dispose();
      assert.ok(result, 'the command answers');
      const last = await c.request('bundle.get', {});
      if (result.analysis) {
        const a = result.analysis;
        assert.ok(a.totalBytes > 0 && a.packages.length > 0, JSON.stringify(a).slice(0, 300));
        assert.ok(a.packages.every((p, i) => i === 0 || a.packages[i - 1].bytes >= p.bytes), 'largest first');
        assert.ok(a.packages.every((p) => p.files.length <= 200 && p.fileCount >= p.files.length));
        assert.ok(a.packages.some((p) => p.name === '(app)'), a.packages.map((p) => p.name).join(', '));
        await waitFor('the bundle/analysis event', async () => (seen.length ? true : undefined), 10000);
        assert.deepStrictEqual(seen.at(-1), a);
        assert.deepStrictEqual(last.analysis, a);
        const top = a.packages[0];
        console.log(`      ${a.totalBytes} B, ${a.packages.length} packages, largest ${top.name} (${top.bytes} B)`);
      } else {
        assert.ok(/^Run the app first/.test(result.status ?? ''), JSON.stringify(result));
        assert.strictEqual(last.status, result.status);
        console.log(`      ${result.status}`);
      }
    });

    // docs/vscode/run-debug/device-settings.md, acceptance 1, 3, 4, 6 and 7 (Android). The appearance is read back from
    // the device; the others must apply without an error. The language is checked by hand: it restarts the app.
    check('changes the device settings through the commands, and puts them back', async () => {
      const c = daemon.connection;
      const { execFileSync } = require('node:child_process');
      const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      const caps = await c.request('deviceSettings.capabilities', {});
      assert.strictEqual(caps.platform, device.platform);
      assert.strictEqual(caps.physicalIos, false);
      assert.strictEqual(caps.biometricName, device.platform === 'ios' ? 'Face ID' : 'Fingerprint');
      const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(require('node:os').homedir(), 'Library/Android/sdk');
      const adb = (...args) => execFileSync(path.join(sdk, 'platform-tools', 'adb'), args, { encoding: 'utf8' });
      const dark = () => (device.platform === 'ios'
        ? execFileSync('xcrun', ['simctl', 'ui', e2eDevice, 'appearance'], { encoding: 'utf8' }).trim() === 'dark'
        : /yes/.test(adb('shell', 'cmd', 'uimode', 'night')));
      const wasDark = dark();
      // A failure would show a warning and leave the setting as it was: the reads below catch that.
      await vscode.commands.executeCommand('dockside.setAppearance', wasDark ? 'LIGHT' : 'DARK');
      await waitFor('the other appearance', () => dark() !== wasDark, 10000);
      await vscode.commands.executeCommand('dockside.setAppearance', wasDark ? 'DARK' : 'LIGHT');
      await waitFor('the appearance back', () => dark() === wasDark, 10000);
      await c.request('deviceSettings.setCleanStatusBar', { on: true });
      await c.request('deviceSettings.setCleanStatusBar', { on: false });
      if (device.platform === 'ios') await c.request('deviceSettings.setIncreaseContrast', { on: false });
      await c.request('deviceSettings.setLocation', caps.locationPresets.find((p) => p.name === 'Tokyo'));
      await c.request('deviceSettings.paste', { text: 'Dockside clipboard' });
      await assert.rejects(c.request('deviceSettings.setLocale', { locale: 'french please' }), /language tag/);
      if (device.platform === 'android') {
        // On iOS a link to another scheme asks for confirmation first.
        await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
        await vscode.commands.executeCommand('dockside.openUrlOnDevice', 'expoapp://explore');
        await waitFor('the app at /explore', async () => (await c.request('router.state', {})).current?.display === '/explore', 20000);
        await c.request('router.open', { target: '/' });
      }
      // Last: a permission change ends the app's process on both platforms, so the app is run again after.
      await c.request('deviceSettings.setPermission', { permission: 'CAMERA', action: 'GRANT' });
      if (device.platform === 'android') {
        const { run } = await c.request('run.getState', {});
        assert.match(adb('shell', 'dumpsys', 'package', run.appId), /android\.permission\.CAMERA: granted=true/);
      }
      await c.request('deviceSettings.setPermission', { permission: 'CAMERA', action: 'RESET' });
      await c.request('run.relaunch', {});
      await waitFor('the app to connect again', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
    });

    // docs/vscode/run-debug/crashes.md, acceptance 1 to 4. The app is crashed by hand (a signal on iOS, `am crash` on
    // Android), then run again so the next checks have it.
    check('finds a native crash of the app, with its report, and runs it again', async () => {
      const c = daemon.connection;
      const device = await c.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      const { execFileSync } = require('node:child_process');
      // Only an app that was connected is watched: a crash before the app connects is listed on Refresh, not announced.
      await waitFor('the app to connect', async () => (await c.request('debugger.getState', {})).canAttach, 60000);
      const before = new Set((await c.request('crash.list', { refresh: true })).crashes.map((x) => x.id));
      const changed = [];
      const off = c.on('crash/changed', (r) => changed.push({ at: Date.now(), crashes: r.crashes }));
      const start = Date.now();
      try {
        if (device.platform === 'ios') {
          const line = execFileSync('ps', ['-axo', 'pid=,command='], { encoding: 'utf8' }).split('\n')
            .find((l) => l.includes(`/Devices/${e2eDevice}/data/Containers/Bundle/Application/`) && /\.app\/expoapp(\s|$)/.test(l.trim()));
          assert.ok(line, 'the app\'s process was not found');
          process.kill(Number(line.trim().split(/\s+/)[0]), 'SIGSEGV');
        } else {
          const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(require('node:os').homedir(), 'Library/Android/sdk');
          execFileSync(path.join(sdk, 'platform-tools', 'adb'), ['shell', 'am', 'crash', 'dev.dockside.examples.expoapp']);
        }
        // The service reads the device from 2 s after the app is seen gone, then every 2 s for 30 s: iOS writes the .ips late.
        const isNew = (list) => list.find((x) => !before.has(x.id));
        const announced = await waitFor('the crash to be found after the app stopped answering', () => changed.map((e) => isNew(e.crashes)).find(Boolean), 60000).catch(() => undefined);
        const crash = announced ?? await waitFor('the crash on a refresh', async () => isNew((await c.request('crash.list', { refresh: true })).crashes), 60000);
        console.log(`      ${announced ? 'found by the watcher' : 'found on a refresh only'} after ${((Date.now() - start) / 1000).toFixed(1)} s: ${crash.title}${crash.reason ? `: ${crash.reason.slice(0, 80)}` : ''}; ${crash.frames.length} frames`);
        assert.strictEqual(crash.platform, device.platform);
        assert.ok(crash.frames.length > 0, 'no frames');
        if (device.platform === 'ios') assert.strictEqual(crash.title, 'SIGSEGV');
        const { raw } = await c.request('crash.report', { id: crash.id });
        assert.ok(raw.length > 100, 'empty report');
      } finally {
        off.dispose();
      }
      // Run again: the earlier crashes stay listed and no new one comes.
      events.length = 0;
      const count = (await c.request('crash.list', {})).crashes.length;
      await vscode.commands.executeCommand('dockside.run');
      await waitRun('the app to launch again', (e) => e.event === 'run/state' && e.payload.state === 'launched', 5 * 60000);
      assert.strictEqual((await c.request('crash.list', { refresh: true })).crashes.length, count);
    });

    check('attaches js-debug, stops at breakpoints and exceptions in the sources, and reattaches', async () => {
      const c = daemon.connection;
      const { execFileSync } = require('node:child_process');
      const device = (await c.request('device.list', {})).devices.find((d) => d.id === e2eDevice);
      const openUrl = (url) => {
        if (device.platform === 'ios') execFileSync('xcrun', ['simctl', 'openurl', e2eDevice, url]);
        else {
          const sdk = process.env.ANDROID_HOME || path.join(require('node:os').homedir(), 'Library/Android/sdk');
          execFileSync(path.join(sdk, 'platform-tools', 'adb'), ['shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-d', url]);
        }
      };
      const ours = (s) => s && s.configuration.__docksideSession;
      const started = [];
      const ended = [];
      const subs = [
        vscode.debug.onDidStartDebugSession((s) => ours(s) && started.push(s)),
        vscode.debug.onDidTerminateDebugSession((s) => ours(s) && ended.push(s)),
      ];
      const topFrame = async (stop) => {
        const { stackFrames } = await stop.session.customRequest('stackTrace', { threadId: stop.body.threadId, levels: 5 });
        return stackFrames[0];
      };
      const resume = (stop) => stop.session.customRequest('continue', { threadId: stop.body.threadId });
      const nextStop = async (what, from, timeoutMs = 60000) => {
        await waitFor(what, () => stops.length > from, timeoutMs).catch(async (e) => {
          const status = await c.request('debugger.status', {});
          throw new Error(`${e.message}; ${status.pausedEvents} pauses; proxy saw:\n        ${status.recentCommands.slice(-30).join('\n        ')}`);
        });
        return stops[from];
      };
      const product = path.join(api.app.root, 'src', 'app', 'shop', '[id].tsx');
      const bp = new vscode.SourceBreakpoint(new vscode.Location(vscode.Uri.file(product), new vscode.Position(12, 0)));
      const line12 = new vscode.SourceBreakpoint(new vscode.Location(vscode.Uri.file(product), new vscode.Position(11, 0)));
      try {
        // 1. A session starts on its own when the app connects. Relaunched, the app also starts from the home screen:
        // the check before this one leaves it on the crash screen, where a deep link does not navigate, and on
        // Android a JS reload would open that screen again (the Activity keeps the last deep link).
        const first = started.length;
        await c.request('run.relaunch', {});
        const session = await waitFor('the debug session', () => started[first], 60000).catch(async (e) => {
          const jsDebug = vscode.extensions.getExtension('ms-vscode.js-debug');
          throw new Error(`${e.message}; js-debug ${jsDebug ? (jsDebug.isActive ? 'active' : 'present') : 'missing'}; daemon ${JSON.stringify(await c.request('debugger.getState', {}))}`);
        });
        console.log(`      session "${session.name}"`);
        assert.ok(session.name.startsWith('React Native: '), session.name);

        // 2. A breakpoint in the sources stops there; the frame evaluates.
        await new Promise((r) => setTimeout(r, 5000));
        vscode.debug.addBreakpoints([bp]);
        await new Promise((r) => setTimeout(r, 2000));
        let from = stops.length;
        openUrl('expoapp://shop/3');
        const stop = await nextStop('the breakpoint', from);
        const frame = await topFrame(stop);
        console.log(`      stopped (${stop.body.reason}) at ${frame.source?.path ? path.basename(frame.source.path) : frame.source?.name}:${frame.line}`);
        assert.strictEqual(frame.source?.path, product, `paused in ${frame.source?.path ?? frame.source?.name}`);
        assert.strictEqual(frame.line, 13);
        const value = await stop.session.customRequest('evaluate', { expression: 'id', frameId: frame.id, context: 'repl' });
        assert.strictEqual(value.result, "'3'", `id evaluated to ${value.result}`);
        // Dockside's own connection keeps answering while the app is paused.
        const { entries } = await Promise.race([
          c.request('log.get', {}),
          new Promise((_, reject) => setTimeout(() => reject(new Error('log.get did not answer while paused')), 5000)),
        ]);
        // Step Over goes to the next line.
        vscode.debug.removeBreakpoints([bp]);
        const stepFrom = stops.length;
        await stop.session.customRequest('next', { threadId: stop.body.threadId });
        const stepped = await nextStop('the step', stepFrom, 15000);
        const steppedFrame = await topFrame(stepped);
        console.log(`      paused: log.get gave ${entries.length} entries; Step Over stopped (${stepped.body.reason}) at ${path.basename(steppedFrame.source?.path ?? '?')}:${steppedFrame.line}`);
        assert.strictEqual(steppedFrame.source?.path, product);
        assert.strictEqual(steppedFrame.line, 14);
        await resume(stepped);
        for (const s of stops.slice(from + 1)) await resume(s).catch(() => undefined);

        // 3. Pausing on caught exceptions stops in the screen that throws.
        from = stops.length;
        await stop.session.customRequest('setExceptionBreakpoints', { filters: ['all'] });
        openUrl('expoapp://shop/crash');
        let thrown;
        for (let i = 0; i < 30 && !thrown; i++) {
          const s = await nextStop('an exception pause', from + i);
          const f = await topFrame(s);
          if (f.source?.path?.endsWith(path.join('shop', 'crash.tsx'))) thrown = { s, f };
          else await resume(s);
        }
        assert.ok(thrown, 'no pause in crash.tsx');
        console.log(`      stopped (${thrown.s.body.reason}) at crash.tsx:${thrown.f.line}`);
        await thrown.s.session.customRequest('setExceptionBreakpoints', { filters: [] });
        await resume(thrown.s);
        await new Promise((r) => setTimeout(r, 1000));
        for (const s of stops.slice(stops.indexOf(thrown.s) + 1)) await resume(s).catch(() => undefined);
        openUrl('expoapp://');

        // 5. Detach: the app stays connected; Attach Debugger starts a new session.
        const before = started.length;
        await vscode.debug.stopDebugging(session);
        await waitFor('the session to end', () => ended.includes(session), 15000);
        const state = await waitFor('the detached state', async () => {
          const s = await c.request('debugger.getState', {});
          return !s.attached && s;
        }, 15000);
        assert.ok(state.canAttach, 'the app disconnected when the debugger was stopped');
        await new Promise((r) => setTimeout(r, 2000));
        assert.strictEqual(started.length, before, 'a session came back on its own after Stop');
        await vscode.commands.executeCommand('dockside.attachDebugger');
        const again = await waitFor('the new session', () => started[before], 30000);
        console.log(`      reattached: "${again.name}"`);

        // 4. Reload: the app's DevTools connection survives it, so the session goes on (no new one piles up), and a
        // breakpoint on a line Hermes cannot place (the destructuring on line 12) is placed on the next line.
        vscode.debug.addBreakpoints([line12]);
        assert.ok((await c.request('run.reload', {})).delivered, 'Reload was not delivered');
        await new Promise((r) => setTimeout(r, 6000));
        from = stops.length;
        openUrl('expoapp://shop/4');
        const after = await nextStop('the breakpoint after the reload', from);
        const afterFrame = await topFrame(after);
        console.log(`      after reload: stopped (${after.body.reason}) at ${path.basename(afterFrame.source?.path ?? '?')}:${afterFrame.line}`);
        assert.strictEqual(afterFrame.source?.path, product);
        assert.ok(afterFrame.line === 12 || afterFrame.line === 13, `line ${afterFrame.line}`);
        vscode.debug.removeBreakpoints([line12]);
        await resume(after);
        for (const s of stops.slice(from + 1)) await resume(s).catch(() => undefined);
        const live = started.filter((s) => !ended.includes(s));
        assert.deepStrictEqual(live.map((s) => s.id), [again.id], `${live.length} sessions running`);

        // 7. With dockside.debugger.autoAttach off, the relaunched app gets no session (the daemon reads the change
        // without a restart).
        const config = vscode.workspace.getConfiguration('dockside');
        await config.update('debugger.autoAttach', false, vscode.ConfigurationTarget.Global);
        try {
          await new Promise((r) => setTimeout(r, 1000));
          await vscode.commands.executeCommand('dockside.detachDebugger');
          await waitFor('the session to end', () => ended.includes(again), 15000);
          const count = started.length;
          await c.request('run.relaunch', {});
          await new Promise((r) => setTimeout(r, 15000));
          const state = await c.request('debugger.getState', {});
          assert.ok(state.canAttach, 'the relaunched app did not connect');
          assert.ok(!state.attached && started.length === count, 'a session started with autoAttach off');
          console.log('      autoAttach off: the relaunched app connected, no session');
        } finally {
          await config.update('debugger.autoAttach', undefined, vscode.ConfigurationTarget.Global);
        }
      } finally {
        vscode.debug.removeBreakpoints([bp, line12]);
        subs.forEach((s) => s.dispose());
      }
    });

    // Step 5 of the acceptance, Android only: adb reverse rules die with the adb server; Dockside puts them back.
    check('keeps the bundler reachable on Android after the adb server restarts', async () => {
      const device = await daemon.connection.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      if (device?.platform !== 'android') return console.log('      skipped: not an Android device');
      const { execFileSync } = require('node:child_process');
      const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(require('node:os').homedir(), 'Library/Android/sdk');
      const adb = (...args) => execFileSync(path.join(sdk, 'platform-tools', 'adb'), args, { encoding: 'utf8' });
      const { metro } = await daemon.connection.request('run.getState', {});
      adb('kill-server');
      const start = Date.now();
      await waitFor('the reverse rule to come back', () => {
        try {
          return adb('reverse', '--list').includes(`tcp:${metro.port}`);
        } catch {
          return false; // the emulator is not back on the new adb server yet
        }
      }, 60000);
      console.log(`      reverse tcp:${metro.port} back after ${((Date.now() - start) / 1000).toFixed(1)} s`);
      let delivered = false;
      for (const end = Date.now() + 60000; !delivered && Date.now() < end;) {
        delivered = (await daemon.connection.request('run.reload', {})).delivered;
        if (!delivered) await new Promise((r) => setTimeout(r, 2000));
      }
      assert.ok(delivered, 'Reload was not delivered after the adb restart');
      console.log(`      Reload delivered ${((Date.now() - start) / 1000).toFixed(1)} s after the restart`);
    });

    check('Rebuild and Run starts a build, and Stop ends it', async () => {
      events.length = 0;
      await vscode.commands.executeCommand('dockside.rebuildAndRun');
      const build = await waitRun('a build process', (e) => e.event === 'process/started' && e.payload.kind === 'build', 10 * 60000);
      await new Promise((r) => setTimeout(r, 3000));
      await vscode.commands.executeCommand('dockside.stop');
      await waitFor('the build to exit', () => events.find((e) => e.event === 'process/exited' && e.payload.id === build.payload.id), 120000);
      await waitFor('the run to be idle', () => events.some((e) => e.event === 'run/state' && e.payload.state === 'idle'), 10000);
      const metro = await daemon.connection.request('run.getState', {});
      console.log(`      after Stop: run ${metro.run.state}, Metro ${metro.metro.state}${metro.metro.external ? ' (external, left running)' : ''}`);
    });

    // docs/vscode/run-debug/flavours.md, acceptance 3 and 4: the flavour's variables reach Metro, and switching
    // flavour builds again and restarts Dockside's Metro on the same port.
    check('starts Metro on the port set in the settings', async () => {
      await vscode.commands.executeCommand('dockside.stop');
      await withSettings(async (set) => {
        await set('metro.port', 8090);
        await waitFor('the daemon to have port 8090', async () => (await daemon.connection.request('settings.get', {})).metroPort === 8090, 10000);
        events.length = 0;
        await vscode.commands.executeCommand('dockside.run');
        await waitRun('the app to launch', (e) => e.event === 'run/state' && e.payload.state === 'launched', 30 * 60000);
        const { metro } = await daemon.connection.request('run.getState', {});
        assert.strictEqual(metro.port, 8090, `Metro is on ${metro.port}`);
        await vscode.commands.executeCommand('dockside.stop');
      });
    });

    check('runs a custom build command and installs the app it prints', async () => {
      const { execFileSync } = require('node:child_process');
      const os = require('node:os');
      const { run } = await daemon.connection.request('run.getState', {});
      const appId = run?.appId ?? events.find((e) => e.event === 'run/state' && e.payload.state === 'launched')?.payload.appId;
      assert.ok(appId, 'no app id from the earlier runs');
      const device = await daemon.connection.request('device.list', {}).then((r) => r.devices.find((d) => d.id === e2eDevice));
      // The "build" copies the app installed by the earlier runs, and prints where.
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-custom-'));
      let built;
      if (device.platform === 'ios') {
        const installed = execFileSync('xcrun', ['simctl', 'get_app_container', e2eDevice, appId, 'app'], { encoding: 'utf8' }).trim();
        built = path.join(dir, path.basename(installed));
        execFileSync('cp', ['-R', installed, built]);
      } else {
        const adb = path.join(process.env.ANDROID_HOME ?? path.join(os.homedir(), 'Library/Android/sdk'), 'platform-tools', 'adb');
        const remote = execFileSync(adb, ['shell', 'pm', 'path', appId], { encoding: 'utf8' }).split('\n')[0].replace(/^package:/, '').trim();
        built = path.join(dir, 'app.apk');
        execFileSync(adb, ['pull', remote, built]);
      }
      const command = `echo "building for $DOCKSIDE_DEVICE_ID"; echo '${built}'`;
      try {
        await withSettings(async (set) => {
          await set('build.mode', 'custom');
          await set(device.platform === 'ios' ? 'build.iosCommand' : 'build.androidCommand', command);
          await waitFor('the daemon to have the custom build', async () => (await daemon.connection.request('settings.get', {})).buildMode === 'custom', 10000);
          events.length = 0;
          await vscode.commands.executeCommand('dockside.rebuildAndRun');
          await waitRun('the custom-built app to launch', (e) => e.event === 'run/state' && e.payload.state === 'launched', 10 * 60000);
          const steps = runSteps();
          assert.ok(steps.some((s) => /^Building/.test(s)) && steps.some((s) => /^Installing/.test(s)), `no build or install step: ${steps.join(', ')}`);
          console.log(`      installed ${built}`);
          await vscode.commands.executeCommand('dockside.stop');
        });
        await waitFor('the daemon to have the default build mode', async () => (await daemon.connection.request('settings.get', {})).buildMode === 'auto', 10000);
      } finally {
        fs.rmSync(dir, { recursive: true, force: true });
      }
    });

    check('runs the chosen flavour, then another, with its variables in Metro', async () => {
      const { execFileSync } = require('node:child_process');
      const file = path.join(api.app.root, 'package.json');
      const original = fs.readFileSync(file, 'utf8');
      const metroEnv = (port) => {
        const pid = execFileSync('lsof', ['-t', `-iTCP:${port}`, '-sTCP:LISTEN'], { encoding: 'utf8' }).trim().split('\n')[0];
        return { pid, env: execFileSync('ps', ['eww', '-o', 'command=', '-p', pid], { encoding: 'utf8' }) };
      };
      const runWith = async (name) => {
        assert.strictEqual((await daemon.connection.request('flavor.select', { name })).selected, name);
        events.length = 0;
        await vscode.commands.executeCommand('dockside.run');
        await waitRun(`the app to launch with ${name}`, (e) => e.event === 'run/state' && e.payload.state === 'launched', 30 * 60000);
        const { metro } = await daemon.connection.request('run.getState', {});
        assert.ok(!metro.external, 'Metro is external: stop the bundler started outside Dockside first');
        const built = events.some((e) => e.event === 'process/started' && e.payload.kind === 'build');
        const seen = metroEnv(metro.port);
        assert.ok(seen.env.includes(`APP_ENV=${name}`), `Metro (pid ${seen.pid}) does not have APP_ENV=${name}`);
        console.log(`      ${name}: ${built ? 'built' : 'no build'}; Metro pid ${seen.pid} on ${metro.port} with APP_ENV=${name}`);
        return { built, port: metro.port, pid: seen.pid };
      };
      try {
        const pkg = JSON.parse(original);
        pkg.scripts = { ...pkg.scripts, 'ios:int': 'APP_ENV=int expo run:ios', 'ios:prd': 'APP_ENV=prd expo run:ios' };
        fs.writeFileSync(file, JSON.stringify(pkg, null, 2) + '\n');
        await daemon.connection.request('flavor.list', { refresh: true });
        const first = await runWith('int');
        const second = await runWith('prd');
        assert.ok(second.built, 'switching flavour did not build again');
        assert.strictEqual(second.port, first.port, 'Metro moved to another port');
        assert.notStrictEqual(second.pid, first.pid, 'Metro was not restarted');
      } finally {
        fs.writeFileSync(file, original);
        await daemon.connection.request('flavor.list', { refresh: true }).catch(() => undefined);
        await vscode.commands.executeCommand('dockside.stop');
      }
    });
  }

  if (e2eDevice) {
    const streaming = (what, read) => waitFor(what, async () => {
      const s = await read();
      if (s?.state === 'failed') assert.fail(`${what}: ${s.message}`);
      return s?.state === 'streaming' ? s : undefined;
    }, 5 * 60000);

    // docs/vscode/run-debug/device.md, acceptance 2 to 4 (what can be checked without looking at the screen).
    check('presses hardware buttons, rotates and types on the device', async () => {
      const c = daemon.connection;
      if ((await c.request('device.getState', {})).selected?.id !== e2eDevice) await c.request('device.select', { id: e2eDevice });
      const session = await streaming('the device to stream', async () => (await c.request('device.getState', {})).session);
      const caps = session.capabilities;
      console.log(`      ${session.device.name}: ${caps.backend}, buttons ${caps.buttons.join(', ')}, rotation ${caps.rotation}, multitouch ${caps.multiTouch}`);
      for (const button of ['volumeUp', 'volumeDown'].filter((b) => caps.buttons.includes(b))) await c.request('device.button', { button });
      if (caps.rotation) {
        await c.request('device.rotate', { turns: 1 });
        await c.request('device.rotate', { turns: -1 });
      } else {
        await assert.rejects(c.request('device.rotate', { turns: 1 }));
      }
      await c.request('device.key', { key: 'escape' });
      await assert.rejects(c.request('device.key', {}), /Give key or text/);
    });

    // docs/vscode/run-debug/device.md, acceptance 6. DOCKSIDE_E2E_MIRROR=<a second device nobody else uses>.
    const mirrorDevice = process.env.DOCKSIDE_E2E_MIRROR;
    if (mirrorDevice) {
      check(`mirrors to ${mirrorDevice}, then stops`, async () => {
        const c = daemon.connection;
        const mirrored = [];
        const off = c.on('device/mirror', ({ session }) => mirrored.push(session));
        try {
          await assert.rejects(c.request('device.startMirror', { id: e2eDevice }), /already shown/);
          await c.request('device.startMirror', { id: mirrorDevice });
          const session = await streaming('the mirror to stream', async () => (await c.request('device.getState', {})).mirror);
          assert.strictEqual(session.device.id, mirrorDevice, `mirroring ${session.device.id}`);
          console.log(`      ${session.device.name}: ${session.capabilities.backend}`);
          assert.ok(mirrored.some((s) => s?.state === 'streaming'), 'no device/mirror event');
          // mirror-and-test-recording.md: a new mirror starts in sync, and Resync is accepted.
          assert.ok((await c.request('mirror.getSync', {})).inSync, 'a new mirror is out of sync');
          await vscode.commands.executeCommand('dockside.resyncMirror');
          await vscode.commands.executeCommand('dockside.stopMirror');
          await waitFor('the mirror to stop', async () => !(await c.request('device.getState', {})).mirror, 10000);
          // The event follows the state: wait for it. A null session is left out of the message, so it reads undefined.
          await waitFor('the device/mirror event of the stop', () => mirrored.length > 1 && mirrored[mirrored.length - 1] == null, 5000);
        } finally {
          off.dispose();
          await c.request('device.stopMirror', {}).catch(() => undefined);
        }
      });
    }

    // docs/vscode/run-debug/device.md, acceptance 7: last, as it stops the app.
    check('shuts the device down, and Start Device boots it again', async () => {
      const c = daemon.connection;
      await vscode.commands.executeCommand('dockside.stop');
      await c.request('device.shutdown', {});
      await waitFor('the device to be off', async () => {
        const s = await c.request('device.getState', {});
        return s.selected?.id === e2eDevice && !s.selected.running && !s.session;
      }, 2 * 60000);
      await vscode.commands.executeCommand('dockside.startDevice');
      const session = await streaming('the device to stream again', async () => (await c.request('device.getState', {})).session);
      assert.strictEqual(session.device.id, e2eDevice);
    });
  }

  check('restarts the daemon after it is killed', async () => {
    const before = daemon.state.pid;
    process.kill(before, 'SIGKILL');
    await waitFor('the old daemon to go', () => !alive(before), 10000);
    const state = await waitFor('the restarted daemon', () => (daemon.state.kind === 'running' && daemon.state.pid !== before ? daemon.state : undefined), 90000);
    assert.notStrictEqual(state.pid, before);
    const list = await state.connection.request('device.list', {});
    assert.ok(Array.isArray(list.devices));
  });

  check('stops the daemon on request', async () => {
    const pid = daemon.state.pid;
    await daemon.stop();
    await waitFor('the daemon to exit', () => !alive(pid), 10000);
    assert.strictEqual(daemon.state.kind, 'stopped');
  });

  let failed = 0;
  // DOCKSIDE_E2E_SKIP=<regex>: leave out the checks whose name matches (to shorten a rerun).
  const skip = process.env.DOCKSIDE_E2E_SKIP && new RegExp(process.env.DOCKSIDE_E2E_SKIP);
  for (const [name, f] of checks) {
    if (skip && skip.test(name)) {
      console.log(`  - ${name} (skipped)`);
      continue;
    }
    const start = Date.now();
    try {
      await f();
      console.log(`  ✓ ${name} (${Date.now() - start} ms)`);
    } catch (e) {
      failed++;
      // The whole message (an assertion's diff is in it), then where in this suite it failed.
      const message = e && e.message !== undefined ? String(e.message) : String(e);
      const at = e && e.stack ? e.stack.split('\n').filter((l) => l.includes('index.cjs')).slice(0, 2) : [];
      console.log(`  ✗ ${name}\n      ${[...message.split('\n'), ...at.map((l) => l.trim())].join('\n      ')}`);
    }
  }
  console.log(`${checks.length - failed} passed, ${failed} failed`);
  if (failed) throw new Error(`${failed} integration checks failed`);
};
