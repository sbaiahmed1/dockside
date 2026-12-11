// Runs the integration suite in a downloaded VS Code, on examples/expo-app with the daemon built by
// `./gradlew :daemon:installDist`. DOCKSIDE_JAVA_HOME (or JAVA_HOME) must be a Java 21+ runtime;
// VSCODE_TEST_CACHE reuses a download (default vscode/.vscode-test).
//
// Each run has a fresh VS Code profile (the checks of a first start need one), but the daemon's build cache is kept
// between runs, next to the download: the app installed on the device by the last run is not built again when its
// native code did not change. DOCKSIDE_E2E_FRESH_BUILD=1 starts without it.
import { runTests } from '@vscode/test-electron';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const extension = path.resolve(here, '../..');
const workspace = path.resolve(extension, '../examples/expo-app');
const userData = fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-vscode-test-'));
const javaHome = process.env.DOCKSIDE_JAVA_HOME || process.env.JAVA_HOME || '';
fs.mkdirSync(path.join(userData, 'User'), { recursive: true });
fs.writeFileSync(path.join(userData, 'User', 'settings.json'), JSON.stringify({ 'dockside.daemon.javaHome': javaHome }, null, 2));
const cachePath = process.env.VSCODE_TEST_CACHE || path.join(extension, '.vscode-test');
const keptBuilds = path.join(cachePath, 'dockside-builds');
// Where the daemon keeps it: the extension's global storage (DaemonClient), then BuildCache's folder.
const builds = path.join(userData, 'User', 'globalStorage', 'sbaiahmed1.dockside-rn', 'daemon', 'system', 'dockside', 'builds');
if (!process.env.DOCKSIDE_E2E_FRESH_BUILD && fs.existsSync(keptBuilds)) fs.cpSync(keptBuilds, builds, { recursive: true });

try {
  await runTests({
    version: process.env.VSCODE_VERSION || 'stable',
    cachePath,
    extensionDevelopmentPath: extension,
    extensionTestsPath: path.join(here, 'suite', 'index.cjs'),
    launchArgs: [workspace, '--user-data-dir', userData, '--extensions-dir', path.join(userData, 'extensions'), '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes'],
  });
} catch (e) {
  console.error('Integration tests failed', e);
  process.exitCode = 1;
} finally {
  if (fs.existsSync(builds)) fs.cpSync(builds, keptBuilds, { recursive: true });
  // A failed run keeps VS Code's logs (the Dockside output channel is under logs/) for a look.
  if (process.exitCode) console.error(`VS Code's data and logs: ${userData}`);
  else fs.rmSync(userData, { recursive: true, force: true });
}
