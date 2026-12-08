// Opens examples/expo-app in a downloaded VS Code and runs suite/index.js.
// Needs: your own Metro for examples/expo-app on METRO_PORT (default 8090) and the app running on simulator SIM_UDID.
// Usage: METRO_PORT=8090 SIM_UDID=<udid> node debugger-ext/test/runTest.js
const path = require('path');
const { runTests } = require('@vscode/test-electron');

(async () => {
  try {
    await runTests({
      version: process.env.VSCODE_VERSION || 'stable',
      cachePath: path.resolve(__dirname, '../../.vscode-test'),
      extensionDevelopmentPath: path.resolve(__dirname, '..'),
      extensionTestsPath: path.resolve(__dirname, 'suite/index.js'),
      // No --disable-extensions: js-debug is a built-in extension and must stay enabled.
      launchArgs: [path.resolve(__dirname, '../../../examples/expo-app'), '--disable-workspace-trust', '--skip-welcome', '--skip-release-notes'],
      extensionTestsEnv: { METRO_PORT: process.env.METRO_PORT || '8090', SIM_UDID: process.env.SIM_UDID || '', CASES: process.env.CASES || '' },
    });
  } catch (e) {
    console.error('Spike B failed', e);
    process.exit(1);
  }
})();
