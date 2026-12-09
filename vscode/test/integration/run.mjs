// Runs the integration suite in a downloaded VS Code, on examples/expo-app with the daemon built by
// `./gradlew :daemon:installDist`. DOCKSIDE_JAVA_HOME (or JAVA_HOME) must be a Java 21+ runtime;
// VSCODE_TEST_CACHE reuses a download (default vscode/.vscode-test).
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

try {
  await runTests({
    version: process.env.VSCODE_VERSION || 'stable',
    cachePath: process.env.VSCODE_TEST_CACHE || path.join(extension, '.vscode-test'),
    extensionDevelopmentPath: extension,
    extensionTestsPath: path.join(here, 'suite', 'index.cjs'),
    launchArgs: [workspace, '--user-data-dir', userData, '--extensions-dir', path.join(userData, 'extensions'), '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes'],
  });
} catch (e) {
  console.error('Integration tests failed', e);
  process.exitCode = 1;
} finally {
  // A failed run keeps VS Code's logs (the Dockside output channel is under logs/) for a look.
  if (process.exitCode) console.error(`VS Code's data and logs: ${userData}`);
  else fs.rmSync(userData, { recursive: true, force: true });
}
