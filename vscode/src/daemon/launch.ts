// Where the daemon and its helper are, and how to start them (docs/vscode/foundations/daemon-packaging.md).
import * as fs from 'node:fs';
import * as path from 'node:path';

export interface LaunchSettings {
  /** `dockside.daemon.path`: a `dockside-daemon` launcher to run instead of the bundled one. */
  daemonPath: string;
  /** `dockside.daemon.javaHome`. */
  javaHome: string;
  /** `dockside.daemon.jvmArgs`. */
  jvmArgs: string[];
}

export interface Launch {
  command: string;
  args: string[];
  env: NodeJS.ProcessEnv;
}

/**
 * The bundled daemon is `<extension>/daemon/bin/dockside-daemon` with a runtime in `<extension>/daemon/runtime`.
 * Run from the repository (the development host), the extension uses `daemon/build/install` and the helper the
 * sim-helper build makes, next to `vscode/`.
 */
export function resolveLaunch(extensionPath: string, settings: LaunchSettings, options: { dataDir: string; logDir: string; platform?: NodeJS.Platform; env?: NodeJS.ProcessEnv }): Launch {
  const platform = options.platform ?? process.platform;
  const exe = platform === 'win32' ? 'dockside-daemon.bat' : 'dockside-daemon';
  const repo = path.resolve(extensionPath, '..');
  const launcher = firstExisting([
    settings.daemonPath.trim() || undefined,
    path.join(extensionPath, 'daemon', 'bin', exe),
    path.join(repo, 'daemon', 'build', 'install', 'dockside-daemon', 'bin', exe),
  ]);
  if (!launcher) {
    throw new Error(`The Dockside daemon was not found. Build it with \`./gradlew :daemon:installDist\` or set dockside.daemon.path.`);
  }
  const env: NodeJS.ProcessEnv = { ...(options.env ?? process.env) };
  const runtime = path.join(extensionPath, 'daemon', 'runtime');
  if (settings.javaHome.trim()) env.JAVA_HOME = settings.javaHome.trim();
  else if (fs.existsSync(path.join(runtime, 'bin'))) env.JAVA_HOME = runtime;
  if (settings.jvmArgs.length) env.DOCKSIDE_DAEMON_OPTS = settings.jvmArgs.map(quote).join(' ');
  const args = ['--stdio', '--data-dir', options.dataDir, '--log-dir', options.logDir];
  if (platform === 'darwin') {
    const helper = firstExisting([
      path.join(extensionPath, 'bin', 'dockside-sim-helper'),
      path.join(repo, 'sim-helper', '.build', 'out', 'Products', 'Release', 'dockside-sim-helper'),
      path.join(repo, 'sim-helper', '.build', 'release', 'dockside-sim-helper'),
    ]);
    if (helper) args.push('--sim-helper', helper);
  }
  return { command: launcher, args, env };
}

function firstExisting(paths: (string | undefined)[]): string | undefined {
  return paths.find((p): p is string => !!p && fs.existsSync(p));
}

/** The launcher splits DOCKSIDE_DAEMON_OPTS on spaces and honours double quotes. */
function quote(arg: string): string {
  return /[\s"]/.test(arg) ? `"${arg.replace(/"/g, '\\"')}"` : arg;
}

/** Delays before restarting a daemon that stopped unexpectedly: three tries, then the user decides. */
export const RESTART_DELAYS_MS = [1000, 3000, 9000];
/** A daemon that ran this long counts as healthy again: its next crash starts the tries over. */
export const HEALTHY_AFTER_MS = 60_000;
