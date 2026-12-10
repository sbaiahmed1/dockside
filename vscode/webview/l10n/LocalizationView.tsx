// The Ship → Localization tab (docs/vscode/ship/translations.md; the plugin's LocalizationPanel and TranslationsView).
// Screen: the app's language, the texts that stay untranslated in another one, and the layout with 40% longer text.
// Translations: the app's catalogs side by side, one row per key and one column per language, problems marked; a
// value is edited in place (double-click, Enter or F2; Enter writes it to the file, Escape cancels). The extension
// holds the state (`view/l10n`) and runs every action, so the palette commands show here too.
import { useEffect, useMemo, useRef, useState } from 'react';
import {
  cellOf, editing, FILTERS, type Filter, initialState, type L10nState, LANGUAGES, languagesOf, rowsOf, shortName, toFix,
} from '../../src/l10n/l10n';
import { command, onRaw, requestRaw } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';

const TABS = ['Screen', 'Translations'] as const;
type Tab = (typeof TABS)[number];
/** Rows drawn at once; the filter and search narrow the rest. */
const MAX_ROWS = 1000;

export function LocalizationView({ active }: { active: boolean }) {
  const [state, setState] = useState<L10nState>(initialState());
  const [tab, setTab] = useState<Tab>('Screen');
  const read = useRef(false);

  useEffect(() => onRaw('view/l10n', (p) => setState(p as L10nState)), []);
  useEffect(() => {
    if (!active || read.current) return;
    read.current = true;
    requestRaw('view.l10n', {}).then((s) => setState(s as L10nState), () => undefined);
  }, [active]);

  return (
    <div className="l10n">
      <div className="tab-row" role="tablist" aria-label="Localization">
        {TABS.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>{t}</button>
        ))}
      </div>
      {tab === 'Screen'
        ? <ScreenTab state={state} />
        : <TranslationsTab state={state} active={active && tab === 'Translations'} />}
    </div>
  );
}

function ScreenTab({ state }: { state: L10nState }) {
  const [language, setLanguage] = useState(LANGUAGES[0]);
  const s = state.screen;
  return (
    <>
      <div className="logs-toolbar l10n-bar" role="toolbar" aria-label="Screen">
        <label>Language <input list="l10n-languages" value={language} onChange={(e) => setLanguage(e.target.value)} size={8} aria-label="Language" /></label>
        <datalist id="l10n-languages">{LANGUAGES.map((l) => <option key={l} value={l} />)}</datalist>
        <button disabled={s.busy || !language.trim()} onClick={() => command('dockside.switchLanguage', language.trim())}>Switch Language</button>
        <button disabled={s.busy} onClick={() => command('dockside.systemLanguage')}>System Language</button>
        <button disabled={s.busy || !language.trim()} onClick={() => command('dockside.findUntranslatedText', language.trim())}>Find Untranslated Text</button>
        <button disabled={s.busy} onClick={() => command('dockside.checkPseudoLayout')}>Check Layout (Pseudo)</button>
        <label title="Accented, 40% longer text on the device (until unchecked)">
          <input type="checkbox" checked={s.pseudo} onChange={(e) => command('dockside.togglePseudoText', e.target.checked)} /> Pseudo-localize the screen
        </label>
      </div>
      <div className="release-summary" role="status">{s.busy && <Icon name="loading" spin />} {s.status}</div>
      <ul className="l10n-results" aria-label="Results">
        {s.results.length === 0 && <li className="empty">Results appear here</li>}
        {s.results.map((r, i) => (
          <li key={i} className={r.file ? 'link' : undefined} tabIndex={r.file ? 0 : undefined}
            onClick={() => r.file && command('dockside.l10n.openIssue', r.file, r.line)}
            onKeyDown={(e) => { if (e.key === 'Enter' && r.file) command('dockside.l10n.openIssue', r.file, r.line); }}>{r.text}</li>
        ))}
      </ul>
    </>
  );
}

interface Cell {
  row: number;
  /** 0: the key; 1…: a language. */
  column: number;
}

function TranslationsTab({ state, active }: { state: L10nState; active: boolean }) {
  const t = state.translations;
  const [catalogId, setCatalogId] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');
  const [cell, setCell] = useState<Cell>();
  const [edit, setEdit] = useState<{ cell: Cell; text: string; raw: boolean }>();
  const scanned = useRef(false);
  const table = useRef<HTMLTableElement>(null);

  useEffect(() => {
    if (!active || scanned.current) return;
    scanned.current = true;
    if (!t.scan) command('dockside.refreshTranslations');
  }, [active, t.scan]);
  // Texts on Screen shows its keys across every catalog.
  useEffect(() => {
    if (!t.onScreen) return;
    setFilter('screen');
    setCatalogId(null);
  }, [t.onScreen]);

  const catalogs = t.scan?.catalogs ?? [];
  // With one catalog, it is the one shown; a catalog that went away shows them all.
  const selected = catalogs.find((c) => c.id === catalogId) ?? (catalogId === null && catalogs.length === 1 ? catalogs[0] : undefined);
  const shown = selected ? [selected] : catalogs;
  const languages = useMemo(() => languagesOf(shown), [shown]);
  const onScreen = useMemo(() => new Set(t.onScreen?.keys ?? []), [t.onScreen]);
  const rows = useMemo(() => rowsOf(shown, filter, query, onScreen), [shown, filter, query, onScreen]);
  const visible = rows.slice(0, MAX_ROWS);

  const focusCell = (c: Cell) => {
    setCell(c);
    requestAnimationFrame(() => table.current?.querySelector<HTMLElement>(`[data-cell="${c.row}:${c.column}"]`)?.focus());
  };
  const startEdit = (c: Cell) => {
    if (c.column < 1) return;
    const r = visible[c.row];
    const code = languages[c.column - 1];
    if (!r || !r.catalog.languages.some((l) => l.code === code)) return;
    setCell(c);
    setEdit({ cell: c, ...editing(r.catalog, code, r.key) });
  };
  const commit = () => {
    if (!edit) return;
    const r = visible[edit.cell.row];
    const code = languages[edit.cell.column - 1];
    setEdit(undefined);
    focusCell(edit.cell);
    if (!r) return;
    const before = r.catalog.languages.find((l) => l.code === code)?.entries[r.key];
    if (before && before.value === edit.text) return;
    command('dockside.l10n.setValue', { catalogId: r.catalog.id, language: code, key: r.key, value: edit.text, raw: edit.raw });
  };
  const openAt = (c: Cell | undefined) => {
    const r = c && visible[c.row];
    if (!r) return;
    command('dockside.l10n.open', { catalogId: r.catalog.id, language: c.column >= 1 ? languages[c.column - 1] : r.catalog.source, key: r.key });
  };
  const onKey = (e: React.KeyboardEvent, c: Cell) => {
    const move = (row: number, column: number) => {
      e.preventDefault();
      focusCell({ row: Math.max(0, Math.min(visible.length - 1, row)), column: Math.max(0, Math.min(languages.length, column)) });
    };
    if (e.key === 'ArrowDown') move(c.row + 1, c.column);
    else if (e.key === 'ArrowUp') move(c.row - 1, c.column);
    else if (e.key === 'ArrowRight') move(c.row, c.column + 1);
    else if (e.key === 'ArrowLeft') move(c.row, c.column - 1);
    else if (e.key === 'Enter' || e.key === 'F2') {
      e.preventDefault();
      if (c.column === 0) openAt(c); else startEdit(c);
    }
  };

  return (
    <>
      <div className="logs-toolbar l10n-bar" role="toolbar" aria-label="Translations">
        <ToolbarButton icon="refresh" title="Refresh: read the translation files again" disabled={t.busy} onClick={() => command('dockside.refreshTranslations')} />
        <label>Show <select value={filter} onChange={(e) => setFilter(e.target.value as Filter)} aria-label="Show">
          {FILTERS.map((f) => <option key={f.id} value={f.id}>{f.label}</option>)}
        </select></label>
        <input type="search" placeholder="Search keys and values" value={query} onChange={(e) => setQuery(e.target.value)} aria-label="Search" size={16} />
        <ToolbarButton icon="target" title="Texts on Screen: the keys of the texts the device shows now" disabled={t.busy} onClick={() => command('dockside.translationsOnScreen')} />
        <ToolbarButton icon="go-to-file" title="Open in Editor: the selected value (or key)" disabled={!cell} onClick={() => openAt(cell)} />
      </div>
      <div className="release-summary" role="status" title={t.onScreen?.notFound.join('\n') || undefined}>{t.busy && <Icon name="loading" spin />} {t.status}</div>
      <div className="l10n-split">
        <ul className="l10n-catalogs" role="listbox" aria-label="Catalogs">
          {catalogs.length > 0 && (
            <li role="option" aria-selected={!selected} className={!selected ? 'selected' : undefined} onClick={() => setCatalogId(catalogs.length === 1 ? '' : null)}>
              <b>All catalogs</b> <span className="dim">{catalogs.length} · {catalogs.reduce((n, c) => n + c.keys.length, 0)} keys</span>
              {catalogs.reduce((n, c) => n + toFix(c), 0) > 0 && <span className="l10n-fix"> {catalogs.reduce((n, c) => n + toFix(c), 0)} to fix</span>}
            </li>
          )}
          {catalogs.map((c) => (
            <li key={c.id} role="option" aria-selected={selected?.id === c.id} className={selected?.id === c.id ? 'selected' : undefined} onClick={() => setCatalogId(c.id)} title={`${c.name} (${c.formatLabel})`}>
              {shortName(c)} <span className="dim">{c.languages.map((l) => l.code).join(' ')} · {c.keys.length} keys</span>
              {toFix(c) > 0 && <span className="l10n-fix"> {toFix(c)} to fix</span>}
            </li>
          ))}
        </ul>
        <div className="l10n-grid">
          {catalogs.length > 0 && (
            <table className="style-table l10n-table" ref={table} role="grid" aria-label="Translations" aria-rowcount={rows.length}>
              <thead><tr><th>Key</th>{languages.map((l) => <th key={l}>{l}</th>)}</tr></thead>
              <tbody>
                {visible.map((r, i) => {
                  const unused = r.catalog.unused.includes(r.key);
                  return (
                    <tr key={`${r.catalog.id}\u0000${r.key}`}>
                      <td data-cell={`${i}:0`} tabIndex={cell?.row === i && cell.column === 0 ? 0 : -1} className={cell?.row === i && cell.column === 0 ? 'l10n-selected' : undefined}
                        onClick={() => setCell({ row: i, column: 0 })} onDoubleClick={() => openAt({ row: i, column: 0 })} onKeyDown={(e) => onKey(e, { row: i, column: 0 })}
                        title={unused ? 'No code uses this key (keys built at run time are counted as used when the code shows how).' : undefined}>
                        {!selected && <span className="dim">{shortName(r.catalog)} › </span>}
                        <span className={unused ? 'dim' : undefined}>{r.key}</span>{unused && <span className="dim"> unused</span>}
                      </td>
                      {languages.map((code, j) => {
                        const c = { row: i, column: j + 1 };
                        const isSelected = cell?.row === i && cell.column === j + 1;
                        if (edit && edit.cell.row === i && edit.cell.column === j + 1) {
                          return (
                            <td key={code}>
                              <input className="value-editor" autoFocus value={edit.text} aria-label={`${r.key} in ${code}`}
                                onChange={(e) => setEdit({ ...edit, text: e.target.value })}
                                onKeyDown={(e) => {
                                  if (e.key === 'Enter') { e.preventDefault(); commit(); }
                                  if (e.key === 'Escape') { e.preventDefault(); setEdit(undefined); focusCell(c); }
                                }}
                                onBlur={() => setEdit(undefined)} />
                            </td>
                          );
                        }
                        const shownCell = cellOf(r.catalog, code, r.key);
                        return (
                          <td key={code} data-cell={`${i}:${j + 1}`} tabIndex={isSelected ? 0 : -1} title={shownCell.title}
                            className={[shownCell.mark ? `l10n-${shownCell.mark}` : '', isSelected ? 'l10n-selected' : ''].filter(Boolean).join(' ') || undefined}
                            onClick={() => setCell(c)} onDoubleClick={() => startEdit(c)} onKeyDown={(e) => onKey(e, c)}>{shownCell.text}</td>
                        );
                      })}
                    </tr>
                  );
                })}
              </tbody>
            </table>
          )}
          {rows.length > MAX_ROWS && <div className="release-summary">{rows.length - MAX_ROWS} more keys: narrow them with the filter or the search.</div>}
        </div>
      </div>
    </>
  );
}
