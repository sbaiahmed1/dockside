// The Ship → Bundle tab (docs/vscode/ship/bundle-analysis.md; the plugin's BundlePanel): Analyze Bundle builds the
// running app's production bundle, then a treemap of its largest packages sits above the package list (size, share,
// file count, ⚠ a lighter alternative or duplicate installs). A package opens to its largest files; a file of the
// app's own code opens in the editor on double-click or Enter. Clicking a rectangle picks its package in the list.
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { BundleAnalysis, BundlePackage } from '../../src/protocol/generated';
import { type BundleRunState, formatBundleSize, formatShare, layout, summaryOf, TREEMAP_PACKAGES, warningsOf } from '../../src/bundle/bundle';
import { command, onRaw, request } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';

const EMPTY = 'Analyze Bundle: the production bundle of the running app, by package.';
const BUILDING = 'Building the production bundle (minified, without development code)…';

export function BundleView({ active }: { active: boolean }) {
  const [analysis, setAnalysis] = useState<BundleAnalysis>();
  const [status, setStatus] = useState<string | null>();
  const [running, setRunning] = useState(false);
  const [open, setOpen] = useState<Record<string, boolean>>({});
  const [selected, setSelected] = useState<string>();
  const read = useRef(false);

  useEffect(() => {
    const offs = [
      onRaw('bundle/analysis', (p) => {
        setAnalysis(p as BundleAnalysis);
        setOpen({});
      }),
      onRaw('bundle/status', (p) => setStatus((p as { text?: string | null }).text ?? null)),
      onRaw('view/bundle', (p) => setRunning((p as BundleRunState).running)),
    ];
    return () => offs.forEach((off) => off());
  }, []);

  useEffect(() => {
    if (!active || read.current) return;
    read.current = true;
    request('bundle.get', {}).then((r) => {
      if (r.analysis) setAnalysis((a) => a ?? r.analysis);
      setStatus((s) => s ?? r.status ?? null);
    }, () => undefined);
  }, [active]);

  const pick = (name: string) => {
    setSelected(name);
    document.getElementById(rowId(name))?.scrollIntoView({ block: 'nearest' });
  };
  const toggle = (name: string) => setOpen((o) => ({ ...o, [name]: !o[name] }));
  const total = analysis?.totalBytes ?? 1;
  const line = running ? (status ?? BUILDING) : (status ?? (analysis ? summaryOf(analysis) : EMPTY));

  return (
    <div className="bundle">
      <div className="logs-toolbar" role="toolbar" aria-label="Bundle">
        <ToolbarButton icon="play" title="Analyze Bundle: build the app's production bundle and show what it is made of" disabled={running}
          onClick={() => command('dockside.analyzeBundle')} />
      </div>
      <div className="release-summary" role="status">
        {running && <Icon name="loading" spin />} {line}
        {!running && status && analysis && <div>{summaryOf(analysis)} (the last analysis)</div>}
      </div>
      {analysis && (
        <>
          <Treemap packages={analysis.packages} total={total} selected={selected} onPick={pick} />
          <div className="bundle-list" role="tree" aria-label="Packages">
            {analysis.packages.map((p) => (
              <PackageRow key={p.name} p={p} total={total} isOpen={!!open[p.name]} selected={selected === p.name}
                onSelect={() => setSelected(p.name)} onToggle={() => toggle(p.name)} />
            ))}
          </div>
        </>
      )}
    </div>
  );
}

const rowId = (name: string) => `bundle-package-${name}`;

function PackageRow({ p, total, isOpen, selected, onSelect, onToggle }: {
  p: BundlePackage; total: number; isOpen: boolean; selected: boolean; onSelect(): void; onToggle(): void;
}) {
  const warnings = warningsOf(p);
  return (
    <>
      <div id={rowId(p.name)} role="treeitem" tabIndex={0} aria-expanded={isOpen} aria-selected={selected}
        className={`release-row release-area bundle-row${selected ? ' selected' : ''}`}
        onClick={() => {
          onSelect();
          onToggle();
        }}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') onToggle();
        }}>
        <Icon name={isOpen ? 'chevron-down' : 'chevron-right'} />
        <span className="release-title"><b>{p.name}</b></span>
        <span className="size-number">{formatBundleSize(p.bytes)}</span>
        <span className="muted-inline">{formatShare(p.bytes, total)}</span>
        <span className="muted-inline">· {p.fileCount} {p.fileCount === 1 ? 'file' : 'files'}</span>
      </div>
      {warnings.map((w) => (
        <div key={w} className="bundle-warning"><Icon name="warning" /> {w}</div>
      ))}
      {isOpen && p.files.map((f) => (
        <div key={f.path} role="treeitem" tabIndex={0} className="release-row size-item bundle-file" title={f.path}
          onDoubleClick={() => command('dockside.openBundleFile', f.path)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') command('dockside.openBundleFile', f.path);
          }}>
          <span className="release-title">{f.path}</span>
          <span className="size-number">{formatBundleSize(f.bytes)}</span>
          <span className="muted-inline">{formatShare(f.bytes, total)}</span>
        </div>
      ))}
      {isOpen && p.more && (
        <div className="release-row size-item muted-inline">{p.more.count} more… {formatBundleSize(p.more.bytes)}</div>
      )}
    </>
  );
}

/** The largest packages as rectangles sized by their bytes; a label only where it fits. */
function Treemap({ packages, total, selected, onPick }: { packages: BundlePackage[]; total: number; selected?: string; onPick(name: string): void }) {
  const box = useRef<HTMLDivElement>(null);
  const [size, setSize] = useState({ width: 0, height: 0 });
  useLayoutEffect(() => {
    const el = box.current;
    if (!el) return;
    const measure = () => setSize({ width: el.clientWidth, height: el.clientHeight });
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const items = packages.filter((p) => p.bytes > 0).slice(0, TREEMAP_PACKAGES);
  const rects = layout(items.map((p) => p.bytes), { x: 0, y: 0, width: size.width, height: size.height });
  return (
    <div ref={box} className="bundle-treemap" role="img" aria-label="Packages by size">
      {items.map((p, i) => {
        const r = rects[i];
        const kind = warningsOf(p).length ? ' warn' : p.name === '(app)' ? ' app' : '';
        return (
          <div key={p.name} className={`bundle-cell${kind}${selected === p.name ? ' selected' : ''}`}
            style={{ left: r.x, top: r.y, width: r.width, height: r.height }}
            title={`${p.name}: ${formatBundleSize(p.bytes)} (${formatShare(p.bytes, total)})`}
            onClick={() => onPick(p.name)}>
            {r.width > 40 && r.height > 16 ? `${p.name} ${formatBundleSize(p.bytes)}` : ''}
          </div>
        );
      })}
    </div>
  );
}
