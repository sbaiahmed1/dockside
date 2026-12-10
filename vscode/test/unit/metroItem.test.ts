import { describe, expect, it } from 'vitest';
import { metroItem } from '../../src/run/metroItem';

describe('the Metro status bar item', () => {
  it('is hidden while no bundler runs', () => {
    expect(metroItem({ state: 'stopped', external: false })).toBeUndefined();
  });

  it('shows the port of a running bundler, and says when Dockside did not start it', () => {
    expect(metroItem({ state: 'running', port: 8081, external: false })?.text).toBe('$(server-process) Metro :8081');
    const external = metroItem({ state: 'running', port: 8082, external: true });
    expect(external?.text).toBe('$(server-process) Metro :8082');
    expect(external?.tooltip).toContain('started outside Dockside');
  });

  it('spins while starting and warns with the reason when it failed', () => {
    expect(metroItem({ state: 'starting', port: 8081 })?.text).toBe('$(loading~spin) Metro :8081');
    const failed = metroItem({ state: 'failed', message: 'port 8081 is taken' });
    expect(failed?.text).toBe('$(warning) Metro');
    expect(failed?.tooltip).toContain('port 8081 is taken');
  });
});
