// Downloads VS Code (stable) into spikes/.vscode-test and runs suite/index.js inside it with the spike extension.
// Usage: node frames-ext/test/runTest.js            (synthetic frames)
//        SIM_UDID=<udid> node frames-ext/test/runTest.js   (also real frames from dockside-sim-helper)
const path = require('path');
const { runTests } = require('@vscode/test-electron');

(async () => {
  try {
    await runTests({
      version: process.env.VSCODE_VERSION || 'stable',
      cachePath: path.resolve(__dirname, '../../.vscode-test'),
      extensionDevelopmentPath: path.resolve(__dirname, '..'),
      extensionTestsPath: path.resolve(__dirname, 'suite/index.js'),
      launchArgs: ['--disable-extensions', '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes'],
      extensionTestsEnv: { SIM_UDID: process.env.SIM_UDID || '', SIM_HELPER: process.env.SIM_HELPER || '', FRAMES_DIR: process.env.FRAMES_DIR || '', DURATION_MS: process.env.DURATION_MS || '10000' },
    });
  } catch (e) {
    console.error('Spike A failed', e);
    process.exit(1);
  }
})();
