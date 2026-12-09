// The HTML shell every Dockside webview loads: CSP with a nonce, the webview bundle, and the view's config
// (docs/vscode/foundations/webview-ui.md, "Hosting").
import { randomBytes } from 'node:crypto';
import * as vscode from 'vscode';
import type { ViewConfig } from '../webview-messages';

export function page(webview: vscode.Webview, extensionUri: vscode.Uri, config: ViewConfig): string {
  const nonce = randomBytes(16).toString('base64');
  const media = (file: string) => webview.asWebviewUri(vscode.Uri.joinPath(extensionUri, 'media', file));
  const connect = config.frames ? `ws://127.0.0.1:${config.frames.port}` : `'none'`;
  const csp = [
    `default-src 'none'`,
    `script-src 'nonce-${nonce}'`,
    `style-src ${webview.cspSource}`,
    `img-src ${webview.cspSource} data: blob:`,
    `font-src ${webview.cspSource}`,
    `connect-src ${connect}`,
  ].join('; ');
  const json = JSON.stringify(config).replace(/</g, '\\u003c');
  return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="${csp}">
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="${media('webview.css')}">
</head>
<body>
<div id="root"></div>
<script nonce="${nonce}" id="dockside-config" type="application/json">${json}</script>
<script nonce="${nonce}" src="${media('webview.js')}"></script>
</body>
</html>`;
}
