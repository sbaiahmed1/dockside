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

  check('opens the Dockside panel beside the editor, once', async () => {
    const panels = () => vscode.window.tabGroups.all.flatMap((g) => g.tabs)
      .filter((t) => t.input instanceof vscode.TabInputWebview && t.input.viewType.endsWith('dockside.panel'));
    // The first activation in a workspace opens it.
    await waitFor('the panel', () => panels().length === 1, 10000);
    await vscode.commands.executeCommand('dockside.showDevice');
    await vscode.commands.executeCommand('dockside.showMetroOutput');
    assert.strictEqual(panels().length, 1);
    assert.strictEqual(panels()[0].label, 'Dockside');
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

  // Opt-in: the acceptance of docs/vscode/run-debug/run.md on a device nobody else uses (it boots it, and builds,
  // installs and relaunches the app on it). DOCKSIDE_E2E_DEVICE=<simulator UDID or emulator id>.
  const e2eDevice = process.env.DOCKSIDE_E2E_DEVICE;
  if (e2eDevice) {
    const events = [];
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
      await new Promise((r) => setTimeout(r, 5000));
      assert.deepStrictEqual(await daemon.connection.request('run.reload', {}), { delivered: true });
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
