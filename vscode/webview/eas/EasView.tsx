// The Ship → EAS tab (docs/vscode/ship/eas.md; the plugin's EasPanel): the status line (account, counts, or what went
// wrong, with a Log In button when the CLI is not logged in), the project's recent EAS builds (a finished one
// downloads on double-click or Enter) and its recent OTA updates. The extension holds the state (`view/eas`) and runs
// every action, so the palette commands show here too.
import { useEffect, useRef, useState } from 'react';
import { buildLine, type EasState, initialState, updateLine } from '../../src/eas/eas';
import { command, onRaw, requestRaw } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';

export function EasView({ active }: { active: boolean }) {
  const [state, setState] = useState<EasState>(initialState());
  const [selected, setSelected] = useState<string>();
  const read = useRef(false);

  useEffect(() => onRaw('view/eas', (p) => setState(p as EasState)), []);
  useEffect(() => {
    if (!active || read.current) return;
    read.current = true;
    requestRaw('view.eas', {}).then((s) => setState(s as EasState), () => undefined);
  }, [active]);

  const busy = !!state.busy;
  return (
    <div className="eas">
      <div className="logs-toolbar" role="toolbar" aria-label="EAS">
        <ToolbarButton icon="refresh" title="Refresh: read the builds and updates from EAS" disabled={busy} onClick={() => command('dockside.easRefresh')} />
        <ToolbarButton icon="package" title="Start Build…: build the app on EAS" disabled={busy} onClick={() => command('dockside.easStartBuild')} />
        <ToolbarButton icon="cloud-upload" title="Publish Update…: publish an over-the-air update" disabled={busy} onClick={() => command('dockside.easPublishUpdate')} />
      </div>
      <div className="release-summary" role="status">
        {busy && <Icon name="loading" spin />} {state.busy ?? state.status}
        {!busy && state.notLoggedIn && (
          <div><button onClick={() => command('dockside.easLogin')}>Log In in a Terminal</button></div>
        )}
      </div>
      <h4 className="eas-heading">Builds</h4>
      <div className="eas-list" role="listbox" aria-label="Builds" title="Double-click to download a finished build">
        {state.builds.length === 0 && <p className="muted">No builds</p>}
        {state.builds.map((b) => {
          const open = () => b.artifact && command('dockside.easOpenBuild', b.artifact);
          return (
            <div key={b.id} role="option" tabIndex={0} aria-selected={selected === b.id}
              className={`eas-row${selected === b.id ? ' selected' : ''}${b.artifact ? ' downloadable' : ''}`}
              onClick={() => setSelected(b.id)} onDoubleClick={open} onKeyDown={(e) => e.key === 'Enter' && open()}>
              <div><b>{b.platform}</b>{buildLine(b).slice(b.platform.length)}{b.artifact && <Icon name="cloud-download" />}</div>
              {b.error && <div className="eas-error">{b.error}</div>}
            </div>
          );
        })}
      </div>
      <h4 className="eas-heading">Updates</h4>
      <div className="eas-list" role="listbox" aria-label="Updates">
        {state.updates.length === 0 && <p className="muted">No updates</p>}
        {state.updates.map((u) => (
          <div key={u.id} role="option" tabIndex={0} aria-selected={selected === u.id}
            className={`eas-row${selected === u.id ? ' selected' : ''}`} onClick={() => setSelected(u.id)}>
            {updateLine(u)}
          </div>
        ))}
      </div>
    </div>
  );
}
