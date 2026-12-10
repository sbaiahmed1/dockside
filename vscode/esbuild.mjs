// Two bundles: the extension (Node, CommonJS, `vscode` provided by the host) and the webviews (browser).
import * as esbuild from 'esbuild';

const watch = process.argv.includes('--watch');
const production = process.argv.includes('--production');

const builds = [
  {
    entryPoints: ['src/extension.ts'],
    outfile: 'dist/extension.js',
    platform: 'node',
    format: 'cjs',
    target: 'node20',
    external: ['vscode'],
    // jsonc-parser's "main" is a UMD build that requires its parts at run time; its ES modules bundle.
    alias: { 'jsonc-parser': 'jsonc-parser/lib/esm/main.js' },
  },
  {
    entryPoints: ['webview/main.tsx'],
    outfile: 'media/webview.js',
    platform: 'browser',
    format: 'iife',
    target: 'chrome120',
    jsx: 'automatic',
    define: { 'process.env.NODE_ENV': JSON.stringify(production ? 'production' : 'development') },
    loader: { '.css': 'css', '.ttf': 'file' },
    // The codicon font next to webview.css, under a fixed name.
    assetNames: '[name]',
  },
];

for (const options of builds) {
  const config = { bundle: true, sourcemap: !production, minify: production, logLevel: 'info', ...options };
  if (watch) await (await esbuild.context(config)).watch();
  else await esbuild.build(config);
}
