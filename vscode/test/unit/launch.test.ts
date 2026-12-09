import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { resolveLaunch } from '../../src/daemon/launch';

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

  it('says how to build the daemon when there is none', () => {
    expect(() => resolveLaunch(layout(['x']), settings, dirs)).toThrow(/gradlew :daemon:installDist/);
  });
});
