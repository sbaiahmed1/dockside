// The bundler's status bar item (docs/vscode/foundations/extension-shell.md, "Status bar"): hidden while no
// Metro runs, the port while one does, a spinner while it starts, a warning when it failed.
import type { MetroStatus } from '../protocol/generated';

export interface MetroItem {
  text: string;
  tooltip: string;
}

export function metroItem(m: MetroStatus): MetroItem | undefined {
  const click = 'Click to show the Metro output.';
  switch (m.state) {
    case 'running':
      return {
        text: `$(server-process) Metro :${m.port}`,
        tooltip: m.external
          ? `Metro on port ${m.port}, started outside Dockside: Stop leaves it running.\n${m.note ?? click}`
          : `Metro on port ${m.port}.\n${click}`,
      };
    case 'starting':
      return { text: `$(loading~spin) Metro :${m.port}`, tooltip: `Metro starting on port ${m.port}.\n${click}` };
    case 'failed':
      return { text: '$(warning) Metro', tooltip: `Metro failed: ${m.message ?? 'see its output'}.\n${click}` };
    default:
      return undefined;
  }
}
