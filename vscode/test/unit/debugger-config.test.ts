import { describe, expect, it } from 'vitest';
import { attachConfiguration, SESSION_KEY } from '../../src/debugger/config';

describe('attachConfiguration', () => {
  const target = { webSocketUrl: 'ws://127.0.0.1:5000/devtools/page/dockside-app', port: 5000, title: 'iPhone 17', appRoot: '/work/app' };

  it('attaches js-debug as a node session to the proxy, in the app folder', () => {
    const config = attachConfiguration(target, 'abc');
    expect(config).toMatchObject({ type: 'node', request: 'attach', name: 'React Native: iPhone 17', websocketAddress: target.webSocketUrl, cwd: '/work/app', sourceMaps: true });
    expect(config[SESSION_KEY]).toBe('abc');
  });

  it('skips no files: the Expo bundle is served from node_modules', () => {
    expect(attachConfiguration(target, 'abc').skipFiles).toEqual([]);
  });
});
