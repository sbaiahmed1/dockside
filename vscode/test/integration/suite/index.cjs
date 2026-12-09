// Runs inside the test VS Code. A small runner: each check prints ✓ or ✗, and any failure fails the run.
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vscode = require('vscode');

const ID = 'dockside.dockside';

async function waitFor(what, read, timeoutMs = 60000) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const value = read();
    if (value) return value;
    if (Date.now() > end) throw new Error(`Timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 200));
  }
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

  check('shows the device view', async () => {
    await vscode.commands.executeCommand('dockside.showDevice');
  });

  // Run App itself is not run here: it would relaunch (and maybe rebuild) the app on a simulator in use.
  check('reports the run state, and Reload without a bundler is not delivered', async () => {
    const state = await daemon.connection.request('run.getState', {});
    assert.strictEqual(state.run.state, 'idle');
    assert.strictEqual(state.metro.state, 'stopped');
    assert.deepStrictEqual(state.processes, []);
    assert.deepStrictEqual(await daemon.connection.request('run.reload', {}), { delivered: false });
  });

  check('opens the Metro and Build terminals', async () => {
    await vscode.commands.executeCommand('dockside.showMetroOutput');
    await vscode.commands.executeCommand('dockside.showBuildOutput');
    const names = () => vscode.window.terminals.map((t) => t.name);
    await waitFor('both terminals', () => names().includes('Dockside: Metro') && names().includes('Dockside: Build'), 5000);
  });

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
  for (const [name, f] of checks) {
    const start = Date.now();
    try {
      await f();
      console.log(`  ✓ ${name} (${Date.now() - start} ms)`);
    } catch (e) {
      failed++;
      console.log(`  ✗ ${name}\n      ${e && e.stack ? e.stack.split('\n').slice(0, 3).join('\n      ') : e}`);
    }
  }
  console.log(`${checks.length - failed} passed, ${failed} failed`);
  if (failed) throw new Error(`${failed} integration checks failed`);
};
