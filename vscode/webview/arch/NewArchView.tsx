// The Ship → New Arch tab (docs/vscode/ship/new-architecture.md; the plugin's ArchitecturePanel): the summary lines,
// the libraries with native code (interop-only first) and the old-architecture APIs in the app's code, each opening
// its line. Read each time the tab is shown, and on Check Again.
import { useCallback, useEffect, useState } from 'react';
import { supportTag } from '../../src/arch/arch';
import type { ArchReport } from '../../src/protocol/generated';
import { command, onRaw, request } from '../bus';
import { Icon } from '../Toolbar';

export function NewArchView({ active }: { active: boolean }) {
  const [report, setReport] = useState<ArchReport>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string>();

  const refresh = useCallback(() => {
    setLoading(true);
    request('arch.report', {}).then((r) => { setReport(r); setError(undefined); }, (e: Error) => setError(e.message)).finally(() => setLoading(false));
  }, []);

  useEffect(() => { if (active) refresh(); }, [active, refresh]);
  useEffect(() => onRaw('view/archRefresh', () => refresh()), [refresh]);

  const libraries = report?.libraries ?? [];
  const uses = report?.legacyUses ?? [];
  const root = uses.length ? commonRoot(uses.map((u) => u.file)) : '';
  return (
    <div className="arch">
      <div className="health-row arch-bar">
        <button onClick={refresh} disabled={loading} title="Read the project and ask the running app again">Check Again</button>
        {loading && <Icon name="loading" spin />}
      </div>
      {error && <div className="release-summary" role="alert">{error}</div>}
      <div className="arch-summary" role="status">
        {report?.summary?.map((line) => <div key={line}>{line}</div>)}
      </div>
      {report && report.config && (
        <>
          <section className="health-section" aria-label="Libraries with native code">
            <h4>Libraries with native code</h4>
            {libraries.length === 0 && <p className="muted-inline">None.</p>}
            {libraries.map((l) => (
              <div key={l.name} className={`arch-row${l.ok ? '' : ' arch-interop'}`}>
                <Icon name={l.ok ? 'pass' : 'warning'} /> <b>{l.name}</b> <span className="muted-inline">{l.version}</span>
                <span className="muted-inline">  {l.supportLabel}</span>
                {!l.ok && <span className="arch-tag">{supportTag(l.ok)}</span>}
              </div>
            ))}
          </section>
          <section className="health-section" aria-label="Old-architecture APIs in the app's code">
            <h4>Old-architecture APIs in the app's code (click to open)</h4>
            {uses.length === 0 && <p className="muted-inline">None.</p>}
            {uses.map((u) => (
              <a key={`${u.file}:${u.line}:${u.column}`} href="#" className="arch-row arch-use" title={u.message}
                onClick={(e) => { e.preventDefault(); command('dockside.openSource', u.file, u.line, u.column); }}>
                <b>{u.api}</b> <span className="muted-inline">{u.file.slice(root.length)}:{u.line}</span>
                <div className="muted-inline arch-message">{u.message}</div>
              </a>
            ))}
          </section>
        </>
      )}
    </div>
  );
}

/** The folder all the files share, to show shorter paths. */
function commonRoot(files: string[]): string {
  let root = files[0].slice(0, files[0].lastIndexOf('/') + 1);
  for (const f of files) while (root && !f.startsWith(root)) root = root.slice(0, root.lastIndexOf('/', root.length - 2) + 1);
  return root;
}
