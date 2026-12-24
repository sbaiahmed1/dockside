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
  // JAVA_HOME below is the daemon's own. The launcher puts this one back for what the daemon starts: a Gradle build
  // cannot compile with the bundled runtime.
  env.DOCKSIDE_USER_JAVA_HOME = env.JAVA_HOME ?? '';
  const bundled = path.join(extensionPath, 'daemon');
  const runtime = path.join(bundled, 'runtime');
  const jvmArgs = [...settings.jvmArgs];
  if (settings.javaHome.trim()) {
    env.JAVA_HOME = settings.javaHome.trim();
  } else if (fs.existsSync(path.join(runtime, 'bin'))) {
    env.JAVA_HOME = runtime;
    // The class data archive made with this runtime at build time: a faster start. The JVM ignores an archive it
    // cannot use, with a warning on stderr (the launcher sends the JVM's warnings there, away from JSON-RPC).
    const archive = path.join(bundled, 'dockside.jsa');
    if (launcher === path.join(bundled, 'bin', exe) && fs.existsSync(archive)) jvmArgs.unshift(`-XX:SharedArchiveFile=${archive}`);
  }
  if (jvmArgs.length) env.DOCKSIDE_DAEMON_OPTS = jvmArgs.map(quote).join(' ');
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

/** The modification time the build gives the bundled jars (JAR_TIME_MS in daemon/build.gradle.kts). */
export const JAR_TIME_MS = 946684800000; // 2000-01-01T00:00:00Z

/**
 * Puts back what unpacking the VSIX may lose. The launcher, runtime and helper must be executable: whether the
 * unpacking keeps mode bits is not something to count on. The class archive refuses jars whose modification time
 * differs from the build's, and unpacking gives them the time of the install.
 */
export function prepareBundle(extensionPath: string, platform: NodeJS.Platform = process.platform): void {
  const lib = path.join(extensionPath, 'daemon', 'lib');
  if (fs.existsSync(path.join(extensionPath, 'daemon', 'dockside.jsa'))) {
    for (const name of fs.readdirSync(lib).filter((n) => n.endsWith('.jar'))) {
      const jar = path.join(lib, name);
      try {
        if (fs.statSync(jar).mtimeMs !== JAR_TIME_MS) fs.utimesSync(jar, JAR_TIME_MS / 1000, JAR_TIME_MS / 1000);
      } catch {
        // A read-only install: the daemon starts without the archive.
      }
    }
  }
  if (platform === 'win32') return;
  const files = [
    path.join(extensionPath, 'daemon', 'bin', 'dockside-daemon'),
    path.join(extensionPath, 'daemon', 'runtime', 'bin', 'java'),
    path.join(extensionPath, 'daemon', 'runtime', 'lib', 'jspawnhelper'),
    path.join(extensionPath, 'bin', 'dockside-sim-helper'),
  ];
  for (const file of files) {
    try {
      const mode = fs.statSync(file).mode;
      if ((mode & 0o111) !== 0o111) fs.chmodSync(file, mode | 0o755);
    } catch {
      // Not bundled (a build from the repository): nothing to do.
    }
  }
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
