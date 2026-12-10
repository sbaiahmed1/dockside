// The Previews tab (docs/vscode/inspect/component-previews.md; the plugin's PreviewsPanel): the previews the app
// registered, the selected one's props as a form edited live on the device, the Preview Matrix, and the visual
// regression against saved pictures, and the Screen Tour (ship/screen-tour.md) through its commands, which ask first
// and show the progress; its results and status line come back here like the previews' ones.
import { useEffect, useRef, useState } from 'react';
import type { Preview, PreviewComparison, PreviewComparisons, PreviewProp, PreviewTask } from '../../src/protocol/generated';
import { command, on, onRaw, request, requestRaw } from '../bus';
import { ToolbarButton } from '../Toolbar';
import { comparisonText, fileLine, propNote, valueOf } from './previews';

interface Shown {
  title: string;
  image: string;
  caption?: string;
}

export function PreviewsView({ active }: { active: boolean }) {
  const [previews, setPreviews] = useState<Preview[]>([]);
  const [note, setNote] = useState<string>();
  const [selected, setSelected] = useState<string>();
  const [props, setProps] = useState<PreviewProp[]>();
  const [open, setOpen] = useState<Preview>();
  const [task, setTask] = useState<PreviewTask>({});
  const [status, setStatus] = useState<string>();
  const [results, setResults] = useState<PreviewComparisons>({ results: [] });
  const [shown, setShown] = useState<Shown>();
  const [tourMenu, setTourMenu] = useState(false);
  const selectedRef = useRef(selected);
  selectedRef.current = selected;
  const listRef = useRef(previews);
  listRef.current = previews;

  const loadProps = (id: string | undefined) => {
    setProps(undefined);
    if (!id) return;
    request('preview.props', { id }).then((r) => { if (selectedRef.current === id) setProps(r.props); }, () => { if (selectedRef.current === id) setProps([]); });
  };

  const refresh = () => request('preview.list', {}).then((r) => {
    const before = listRef.current.find((p) => p.id === selectedRef.current);
    setPreviews(r.previews);
    setNote(r.note ?? undefined);
    // The same preview again (its id changes when its line moves): its form read again.
    const again = before && (r.previews.find((p) => p.id === before.id)
      ?? r.previews.find((p) => p.title === before.title && p.location?.file === before.location?.file));
    setSelected(again?.id);
    loadProps(again?.id);
  }, () => undefined);
  const refreshRef = useRef(refresh);
  refreshRef.current = refresh;

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    // After a run or a save, Fast Refresh registers the previews again: wait for it.
    const later = () => {
      clearTimeout(timer);
      timer = setTimeout(() => void refreshRef.current(), 1500);
    };
    const offs = [
      on('preview/open', (o) => setOpen(o.preview ?? undefined)),
      on('preview/task', (t) => {
        setTask(t);
        // A tour runs from its commands: its status line comes with its results.
        if (!t.task) void request('preview.results', {}).then((r) => { setResults(r); if (r.kind === 'screens') setStatus(undefined); }, () => undefined);
      }),
      on('run/state', later),
      onRaw('view/previewsChanged', later),
    ];
    void refresh();
    request('preview.getOpen', {}).then((o) => setOpen(o.preview ?? undefined), () => undefined);
    request('preview.getTask', {}).then(setTask, () => undefined);
    request('preview.results', {}).then(setResults, () => undefined);
    return () => {
      clearTimeout(timer);
      offs.forEach((off) => off());
    };
  }, []);
  useEffect(() => { if (active) void refreshRef.current(); }, [active]);
  // The tour menu closes on a click anywhere else, or Escape wherever the focus is.
  const tourMenuRef = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    if (!tourMenu) return;
    const click = (e: MouseEvent) => { if (!tourMenuRef.current?.contains(e.target as Node)) setTourMenu(false); };
    const key = (e: KeyboardEvent) => { if (e.key === 'Escape') setTourMenu(false); };
    document.addEventListener('mousedown', click);
    document.addEventListener('keydown', key);
    return () => { document.removeEventListener('mousedown', click); document.removeEventListener('keydown', key); };
  }, [tourMenu]);

  const choose = (id: string) => {
    setSelected(id);
    loadProps(id);
  };
  const current = previews.find((p) => p.id === selected);
  const running = !!task.task;

  const show = async (p: Preview) => {
    const r = await request('preview.show', { id: p.id }).catch((e: Error) => ({ shown: false, message: e.message }));
    setStatus(r.shown ? undefined : r.message ?? 'The app did not open the preview.');
    if (r.shown) loadProps(p.id);
  };
  const setProp = async (name: string, value: unknown) => {
    if (!current) return;
    await request('preview.setProps', { id: current.id, values: { [name]: value as never } }).catch(() => undefined);
    loadProps(current.id);
  };

  const image = async (path: string) => String(((await requestRaw('view.image', { path })) as { url: string }).url);

  const matrix = async () => {
    if (!current) return;
    setStatus(undefined);
    try {
      const m = await request('preview.matrix', { id: current.id });
      if (m.stopped) setStatus("Stopped. The device's settings were put back.");
      else if (!m.image) setStatus('Nothing was captured: is the device showing the app?');
      else setShown({ title: `Preview Matrix: ${current.title}`, image: await image(m.image), caption: (m.shots ?? []).join(' · ') });
    } catch (e) {
      setStatus((e as Error).message);
    }
  };
  const saveBaseline = async () => {
    setStatus(undefined);
    try {
      const s = await request('preview.saveBaseline', {});
      setStatus(s.stopped ? "Stopped. The device's settings were put back." : `Saved ${s.saved} pictures in ${s.dir ?? '.dockside/previews'}`);
    } catch (e) {
      setStatus((e as Error).message);
    }
  };
  const compare = async () => {
    setStatus(undefined);
    setTourMenu(false);
    try {
      const c = await request('preview.compare', {});
      setResults(c);
      setStatus(c.stopped ? "Stopped. The device's settings were put back." : `${c.results.filter((r) => r.changed).length} of ${c.results.length} previews changed`);
    } catch (e) {
      setStatus((e as Error).message);
    }
  };
  const showDiff = async (r: PreviewComparison) => {
    if (r.diffImage) setShown({ title: `Changes: ${r.preview} (red)`, image: await image(r.diffImage) });
  };

  return (
    <div className="components previews">
      <div className="logs-toolbar">
        <ToolbarButton icon="refresh" title="Refresh" onClick={() => void refresh()} />
        <ToolbarButton icon="play" title="Show on Device" disabled={!current} onClick={() => current && void show(current)} />
        <ToolbarButton icon="close" title="Back to App" disabled={!open} onClick={() => void request('preview.close', {}).catch(() => undefined)} />
        <ToolbarButton icon="layout" title="Preview Matrix: light and dark, largest text, narrow and landscape" disabled={!current || running} onClick={() => void matrix()} />
        <span className="toolbar-separator" />
        <ToolbarButton icon="save-all" title="Previews: Save Baseline (pictures in .dockside/previews to compare with later)" disabled={running} onClick={() => void saveBaseline()} />
        <ToolbarButton icon="diff" title="Previews: Compare with Baseline" disabled={running} onClick={() => void compare()} />
        <span className="toolbar-separator" />
        <span className="tour-menu" ref={tourMenuRef}>
          <ToolbarButton icon="list-flat" title="Screen Tour: visit every route of the app in light and dark mode, to catch screens that changed" disabled={running} onClick={() => setTourMenu(!tourMenu)} />
          {tourMenu && (
            <div className="tour-menu-items" role="menu">
              <button role="menuitem" title="Visit every route in light and dark mode and keep the pictures (.dockside/tour) to compare with later"
                onClick={() => { setTourMenu(false); command('dockside.tourSaveBaseline'); }}>Save Baseline</button>
              <button role="menuitem" title="Visit every route again and show the screens that changed since the baseline"
                onClick={() => { setTourMenu(false); command('dockside.tourCompare'); }}>Compare with Baseline</button>
            </div>
          )}
        </span>
        <span className="toolbar-separator" />
        <ToolbarButton icon="debug-stop" title="Stop: the device is put back as it was" disabled={!running} onClick={() => void request('preview.stop', {}).catch(() => undefined)} />
      </div>
      {(running || status || results.note || open) && (
        <div className="preview-status" role="status">
          {running ? `${task.task}: ${task.text ?? ''}` : status ?? results.note ?? (open ? `Showing ${open.title} on the device.` : '')}
        </div>
      )}
      <div className="components-split">
        <div className="component-list preview-list" role="listbox" aria-label="Previews" tabIndex={0}
          onKeyDown={(e) => {
            const i = previews.findIndex((p) => p.id === selected);
            if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
              const next = previews[Math.max(0, Math.min(previews.length - 1, i + (e.key === 'ArrowDown' ? 1 : -1)))];
              if (next) choose(next.id);
            } else if (e.key === 'Enter' && current) void show(current);
            else return;
            e.preventDefault();
          }}>
          {previews.length === 0 && <div className="muted preview-empty">{note ?? 'No previews'}</div>}
          {previews.map((p) => (
            <div key={p.id} role="option" aria-selected={p.id === selected} className={p.id === selected ? 'preview-row selected' : 'preview-row'}
              title="Double-click to open the preview() call" onClick={() => choose(p.id)}
              onDoubleClick={() => p.location && command('dockside.openSource', p.location.file, p.location.line, p.location.column)}>
              <span className="preview-title">{p.title}</span>
              {p.location && <span className="muted-inline">{fileLine(p.location)}</span>}
              {open?.id === p.id && <span className="preview-badge">on the device</span>}
            </div>
          ))}
        </div>
        <div className="component-details preview-details">
          {!current
            ? <div className="muted">Choose a preview to edit its props; Show on Device opens it alone.</div>
            : <PropsForm title={current.title} props={props} onSet={(n, v) => void setProp(n, v)} />}
          <Results results={results} onShow={(r) => void showDiff(r)} onOpen={(id) => {
            const p = previews.find((x) => x.id === id);
            if (p) void show(p);
          }} />
        </div>
      </div>
      {shown && (
        <div className="preview-image" role="dialog" aria-label={shown.title} onKeyDown={(e) => e.key === 'Escape' && setShown(undefined)}>
          <div className="preview-image-bar">
            <b>{shown.title}</b>
            {shown.caption && <span className="muted-inline">{shown.caption}</span>}
            <ToolbarButton icon="close" title="Close" onClick={() => setShown(undefined)} />
          </div>
          <div className="preview-image-body"><img src={shown.image} alt={shown.title} /></div>
        </div>
      )}
    </div>
  );
}

/** The props as a form; each change applies to the preview on the device (Enter for text and numbers). */
function PropsForm({ title, props, onSet }: { title: string; props?: PreviewProp[]; onSet(name: string, value: unknown): void }) {
  if (!props) return <div className="muted">Reading the props of {title}…</div>;
  if (!props.length) return <div className="muted">This preview has no props.</div>;
  return (
    <>
      <div className="component-title">Props of <b>{title}</b> (Enter applies a change):</div>
      <table className="style-table preview-props">
        <tbody>
          {props.map((p) => (
            <tr key={p.name} className={p.set ? 'changed' : undefined}>
              <td title={`${p.type}${propNote(p)}`}>{p.name} <span className="muted-inline">({p.type}{propNote(p)})</span></td>
              <td><PropField prop={p} onSet={(v) => onSet(p.name, v)} /></td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  );
}

function PropField({ prop, onSet }: { prop: PreviewProp; onSet(value: unknown): void }) {
  const shown = prop.value === null || prop.value === undefined ? '' : typeof prop.value === 'string' ? prop.value : JSON.stringify(prop.value);
  const [text, setText] = useState(shown);
  useEffect(() => setText(shown), [shown]);
  if (!prop.editable) return <span className="muted-inline">{prop.set ? shown : 'not set'}</span>;
  if (prop.type === 'boolean') {
    return <input type="checkbox" aria-label={prop.name} checked={prop.value === true} onChange={(e) => onSet(e.target.checked)} />;
  }
  if (prop.choices?.length) {
    return (
      <select aria-label={prop.name} value={typeof prop.value === 'string' ? prop.value : ''} onChange={(e) => onSet(e.target.value === '' ? null : e.target.value)}>
        <option value="">{prop.set ? '' : 'not set'}</option>
        {prop.choices.map((c) => <option key={c} value={c}>{c}</option>)}
      </select>
    );
  }
  return (
    <input className="value-editor preview-value" aria-label={prop.name} placeholder={prop.set ? '' : 'not set'} value={text}
      onChange={(e) => setText(e.target.value)}
      onKeyDown={(e) => { if (e.key === 'Enter') onSet(valueOf(prop, text)); else if (e.key === 'Escape') setText(shown); }} />
  );
}

function Results({ results, onShow, onOpen }: { results: PreviewComparisons; onShow(r: PreviewComparison): void; onOpen(id: string): void }) {
  const screens = results.kind === 'screens';
  if (!results.results.length) {
    return <div className="muted preview-results-empty">{screens ? (results.stopped ? "The Screen Tour was stopped: the device's settings were put back." : 'No screen to list from the last Screen Tour.') : 'Compare with Baseline lists the previews here.'}</div>;
  }
  return (
    <div className="preview-results">
      <div className="component-title">{screens ? 'Screen Tour' : 'Compared with the baseline'}{results.stopped ? ' (stopped before the end)' : ''}:</div>
      {results.results.map((r, i) => (
        <div key={`${r.preview}-${i}`} className={r.changed ? 'preview-result changed' : 'preview-result'}>
          <span aria-hidden>{r.changed ? '⚠' : '✓'}</span>
          <span>{r.preview}: {comparisonText(r)}</span>
          {r.diffImage && <button className="link-button" onClick={() => onShow(r)}>See the changes</button>}
          {r.id && <button className="link-button" onClick={() => onOpen(r.id!)}>Show on Device</button>}
        </div>
      ))}
    </div>
  );
}
