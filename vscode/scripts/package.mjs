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
// The Marketplace's Changelog tab (written by release-it from the first release on).
if (fs.existsSync(path.join(vscodeDir, 'CHANGELOG.md'))) copy(path.join(vscodeDir, 'CHANGELOG.md'), 'CHANGELOG.md');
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

// 3b. On macOS with DOCKSIDE_SIGN_IDENTITY: check the Developer ID signatures, then, with notary credentials, have
// Apple notarize the daemon and the helper. The credentials are DOCKSIDE_NOTARY_PROFILE (a profile saved by
// `xcrun notarytool store-credentials`, on a Mac of yours) or an App Store Connect API key (on CI):
// DOCKSIDE_NOTARY_KEY_FILE (its .p8 file), DOCKSIDE_NOTARY_KEY_ID and DOCKSIDE_NOTARY_ISSUER. A bare executable
// cannot be stapled: Gatekeeper looks the ticket up online, as for the plugin's helper.
const identity = process.env.DOCKSIDE_SIGN_IDENTITY ?? '';
const profile = process.env.DOCKSIDE_NOTARY_PROFILE ?? '';
const apiKey = ['DOCKSIDE_NOTARY_KEY_FILE', 'DOCKSIDE_NOTARY_KEY_ID', 'DOCKSIDE_NOTARY_ISSUER'].map((name) => process.env[name] ?? '');
if (apiKey.some(Boolean) && !apiKey.every(Boolean)) throw new Error('An API key needs all of DOCKSIDE_NOTARY_KEY_FILE, DOCKSIDE_NOTARY_KEY_ID and DOCKSIDE_NOTARY_ISSUER.');
const notary = profile ? ['--keychain-profile', profile]
  : apiKey.every(Boolean) ? ['--key', apiKey[0], '--key-id', apiKey[1], '--issuer', apiKey[2]]
    : undefined;
if (darwin && notary && !identity) throw new Error('Notarizing needs DOCKSIDE_SIGN_IDENTITY: Apple notarizes Developer ID signed code only.');
if (darwin && identity) {
  const signed = ['bin/dockside-sim-helper', 'daemon/runtime/bin/java', 'daemon/runtime/lib/jspawnhelper', 'daemon/runtime/lib/server/libjvm.dylib'];
  for (const file of signed) {
    execFileSync('codesign', ['--verify', '--strict', path.join(stage, file)]);
    // codesign writes the details to stderr.
    const details = execFileSync('sh', ['-c', 'codesign -dvv "$0" 2>&1', path.join(stage, file)], { encoding: 'utf8' });
    if (!details.includes(`Authority=${identity}`)) throw new Error(`${file} is not signed with ${identity}.`);
  }
  if (notary) {
    // The whole stage in one ZIP: the notary service checks the code in it (including inside the jars).
    const zip = path.join(vscodeDir, 'build', `notarize-${target}.zip`);
    fs.rmSync(zip, { force: true });
    execFileSync('ditto', ['-c', '-k', '--sequesterRsrc', '--keepParent', stage, zip]);
    console.log('Notarizing the daemon and the helper (a few minutes)...');
    const result = JSON.parse(execFileSync('xcrun', ['notarytool', 'submit', zip, ...notary, '--wait', '--output-format', 'json'], { encoding: 'utf8' }));
    if (result.status !== 'Accepted') {
      const log = execFileSync('xcrun', ['notarytool', 'log', result.id, ...notary], { encoding: 'utf8' });
      throw new Error(`Apple did not accept the submission (${result.status}):\n${log}`);
    }
    console.log(`Accepted by Apple: submission ${result.id}.`);
    fs.rmSync(zip, { force: true });
  }
} else if (darwin) {
  console.log('Not signed with a Developer ID (DOCKSIDE_SIGN_IDENTITY unset): this VSIX runs on this Mac only.');
}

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
