// Builds the platform-specific VSIX of one target (docs/vscode/foundations/daemon-packaging.md, "Layout in the
// VSIX"): the extension bundles, the daemon with its runtime and class archive, and on macOS the simulator helper.
// Usage: npm run package [-- --target darwin-arm64]. Only the machine's own target can be built (the runtime is
// made by the JDK of this machine). The VSIX is staged in build/vsix/<target>, never in vscode/ itself, so a
// development host never picks up a staged daemon.
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';

const vscodeDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const repo = path.resolve(vscodeDir, '..');
const host = `${process.platform}-${process.arch === 'arm64' ? 'arm64' : 'x64'}`;
const targetArg = process.argv.indexOf('--target');
const target = targetArg > 0 ? process.argv[targetArg + 1] : host;
const darwin = target.startsWith('darwin');
const win = target.startsWith('win32');

const run = (cmd, args, cwd = repo) => execFileSync(cmd, args, { cwd, stdio: 'inherit' });

// 1. The daemon bundle (and the signed helper on macOS: ad hoc unless DOCKSIDE_SIGN_IDENTITY is set).
const gradle = path.join(repo, win ? 'gradlew.bat' : 'gradlew');
run(gradle, ['-q', ':daemon:bundle', `-Ptarget=${target}`, ...(darwin ? [':plugin:signSimHelper'] : [])]);
// 2. The extension bundles.
run('npm', ['run', '-s', 'build'], vscodeDir);

// 3. Stage.
const pkg = JSON.parse(fs.readFileSync(path.join(vscodeDir, 'package.json'), 'utf8'));
const stage = path.join(vscodeDir, 'build', 'vsix', target);
fs.rmSync(stage, { recursive: true, force: true });
fs.mkdirSync(stage, { recursive: true });
const copy = (from, to, filter) => fs.cpSync(from, path.join(stage, to), { recursive: true, filter, verbatimSymlinks: true });
copy(path.join(vscodeDir, 'package.json'), 'package.json');
copy(path.join(vscodeDir, 'README.md'), 'README.md');
copy(path.join(repo, 'LICENSE'), 'LICENSE');
copy(path.join(vscodeDir, 'dist', 'extension.js'), 'dist/extension.js');
copy(path.join(vscodeDir, 'media'), 'media', (f) => !f.endsWith('.map'));
copy(path.join(repo, 'daemon', 'build', 'bundle', target, 'daemon'), 'daemon');
if (darwin) {
  copy(path.join(repo, 'plugin', 'build', 'sim-helper', 'dockside-sim-helper'), 'bin/dockside-sim-helper');
  copy(path.join(repo, 'sim-helper', 'THIRD_PARTY_NOTICES'), 'bin/sim-helper-NOTICES.txt');
  // The signing task copies the helper without its mode bits.
  fs.chmodSync(path.join(stage, 'bin', 'dockside-sim-helper'), 0o755);
}
// Everything staged goes in: the stage holds nothing else.
fs.writeFileSync(path.join(stage, '.vscodeignore'), '');

// 4. Package.
const out = path.join(vscodeDir, 'build', `${pkg.name}-${target}-${pkg.version}.vsix`);
fs.rmSync(out, { force: true });
run(path.join(vscodeDir, 'node_modules', '.bin', win ? 'vsce.cmd' : 'vsce'),
  ['package', '--no-dependencies', '--target', target, '--out', out], stage);

// 5. Check the contents: what the extension needs to start the daemon, executable where it must be.
const listing = execFileSync('unzip', ['-Z', out], { encoding: 'utf8' }).split('\n');
const entry = (name) => listing.find((l) => l.endsWith(` extension/${name}`));
const required = ['dist/extension.js', 'media/webview.js', 'daemon/dockside.jsa', 'daemon/runtime/lib/modules', 'daemon/NOTICES.txt'];
const executables = win ? [] : ['daemon/bin/dockside-daemon', 'daemon/runtime/bin/java', 'daemon/runtime/lib/jspawnhelper',
  ...(darwin ? ['bin/dockside-sim-helper'] : [])];
const problems = [];
for (const name of required) if (!entry(name)) problems.push(`missing ${name}`);
if (!listing.some((l) => / extension\/daemon\/lib\/daemon-[^/]+\.jar$/.test(l))) problems.push('missing the daemon jar');
for (const name of executables) {
  const line = entry(name);
  if (!line) problems.push(`missing ${name}`);
  else if (!/^-rwx/.test(line)) problems.push(`${name} is not executable (${line.split(/\s+/)[0]})`);
}
if (problems.length) {
  console.error(`The VSIX is not usable:\n  ${problems.join('\n  ')}`);
  process.exit(1);
}
const mb = (fs.statSync(out).size / 1048576).toFixed(1);
console.log(`${path.relative(repo, out)} (${mb} MB): daemon, runtime, class archive${darwin ? ', simulator helper' : ''}.`);
