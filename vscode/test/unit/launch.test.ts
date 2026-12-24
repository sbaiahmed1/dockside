import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { JAR_TIME_MS, prepareBundle, resolveLaunch } from '../../src/daemon/launch';

const made: string[] = [];
afterAll(() => made.forEach((dir) => fs.rmSync(dir, { recursive: true, force: true })));

function layout(files: string[]): string {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-launch-'));
  made.push(root);
  for (const f of files) {
    fs.mkdirSync(path.dirname(path.join(root, f)), { recursive: true });
    fs.writeFileSync(path.join(root, f), '');
  }
  return root;
}
const settings = { daemonPath: '', javaHome: '', jvmArgs: [] as string[] };
const dirs = { dataDir: '/data', logDir: '/logs', env: { PATH: '/usr/bin' } };

describe('resolveLaunch', () => {
  it('runs the bundled daemon on the bundled runtime, with the bundled helper on macOS', () => {
    const ext = path.join(layout(['ext/daemon/bin/dockside-daemon', 'ext/daemon/runtime/bin/java', 'ext/bin/dockside-sim-helper']), 'ext');
    const launch = resolveLaunch(ext, settings, { ...dirs, platform: 'darwin' });
    expect(launch.command).toBe(path.join(ext, 'daemon/bin/dockside-daemon'));
    expect(launch.env.JAVA_HOME).toBe(path.join(ext, 'daemon/runtime'));
    expect(launch.env.PATH).toBe('/usr/bin');
    expect(launch.env.DOCKSIDE_USER_JAVA_HOME).toBe('');
    expect(resolveLaunch(ext, settings, { ...dirs, env: { JAVA_HOME: '/my/jdk' }, platform: 'darwin' }).env).toMatchObject({ JAVA_HOME: path.join(ext, 'daemon/runtime'), DOCKSIDE_USER_JAVA_HOME: '/my/jdk' });
    expect(launch.args).toEqual(['--stdio', '--data-dir', '/data', '--log-dir', '/logs', '--sim-helper', path.join(ext, 'bin/dockside-sim-helper')]);
  });

  it('falls back to the repository build next to vscode/, and takes the settings first', () => {
    const repo = layout(['daemon/build/install/dockside-daemon/bin/dockside-daemon', 'vscode/package.json', 'mine/dockside-daemon']);
    const ext = path.join(repo, 'vscode');
    expect(resolveLaunch(ext, settings, { ...dirs, platform: 'linux' }).command).toBe(path.join(repo, 'daemon/build/install/dockside-daemon/bin/dockside-daemon'));
    const custom = resolveLaunch(ext, { daemonPath: path.join(repo, 'mine/dockside-daemon'), javaHome: '/jdk', jvmArgs: ['-Xmx512m', '-Dname=a b'] }, { ...dirs, platform: 'linux' });
    expect(custom.command).toBe(path.join(repo, 'mine/dockside-daemon'));
    expect(custom.env.JAVA_HOME).toBe('/jdk');
    expect(custom.env.DOCKSIDE_DAEMON_OPTS).toBe('-Xmx512m "-Dname=a b"');
    expect(custom.args).not.toContain('--sim-helper');
  });

  it('passes the bundled class archive to the bundled daemon only', () => {
    const ext = path.join(layout(['ext/daemon/bin/dockside-daemon', 'ext/daemon/runtime/bin/java', 'ext/daemon/dockside.jsa']), 'ext');
    const archive = `-XX:SharedArchiveFile=${path.join(ext, 'daemon/dockside.jsa')}`;
    expect(resolveLaunch(ext, { ...settings, jvmArgs: ['-Xmx512m'] }, { ...dirs, platform: 'linux' }).env.DOCKSIDE_DAEMON_OPTS).toBe(`${archive} -Xmx512m`);
    // Another Java: the archive belongs to the bundled runtime.
    expect(resolveLaunch(ext, { ...settings, javaHome: '/jdk' }, { ...dirs, platform: 'linux' }).env.DOCKSIDE_DAEMON_OPTS).toBeUndefined();
  });

  it('makes the bundled launcher, runtime and helper executable again, and gives the jars the build time', () => {
    const ext = path.join(layout(['ext/daemon/bin/dockside-daemon', 'ext/daemon/runtime/bin/java', 'ext/daemon/runtime/lib/jspawnhelper', 'ext/bin/dockside-sim-helper', 'ext/daemon/lib/a.jar', 'ext/daemon/dockside.jsa']), 'ext');
    prepareBundle(ext, 'darwin');
    expect(fs.statSync(path.join(ext, 'daemon/lib/a.jar')).mtimeMs).toBe(JAR_TIME_MS);
    for (const f of ['daemon/bin/dockside-daemon', 'daemon/runtime/bin/java', 'daemon/runtime/lib/jspawnhelper', 'bin/dockside-sim-helper']) {
      expect(fs.statSync(path.join(ext, f)).mode & 0o111).toBe(0o111);
    }
  });

  it('says how to build the daemon when there is none', () => {
    expect(() => resolveLaunch(layout(['x']), settings, dirs)).toThrow(/gradlew :daemon:installDist/);
  });
});
