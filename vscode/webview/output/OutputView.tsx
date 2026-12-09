// The Metro or Build tab: the process's output with its colours, following the end while scrolled to it
// (the plugin's ProcessConsoleTab).
import { memo, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { OutputAppended, OutputKind, OutputSnapshot } from '../../src/webview-messages';
import { command, onRaw, requestRaw } from '../bus';
import { Icon } from '../Toolbar';
import { AnsiText, type Line, type Span } from './ansi';

export function OutputView({ kind }: { kind: OutputKind }) {
  const text = useRef(new AnsiText());
  const [lines, setLines] = useState<Line[]>([]);
  const scroller = useRef<HTMLDivElement>(null);
  const atEnd = useRef(true);

  useEffect(() => {
    let frame = 0;
    let pending: string[] | undefined = [];
    const update = () => {
      if (!frame) frame = requestAnimationFrame(() => {
        frame = 0;
        setLines(text.current.lines());
      });
    };
    // What comes while the snapshot is on its way is written after it.
    const off = onRaw('view/output', (p) => {
      const out = p as OutputAppended;
      if (out.kind !== kind) return;
      if (pending) pending.push(out.text);
      else {
        text.current.write(out.text);
        update();
      }
    });
    void requestRaw('view.output', { kind }).then((s) => {
      text.current.clear();
      text.current.write((s as OutputSnapshot).text);
      for (const t of pending ?? []) text.current.write(t);
      pending = undefined;
      update();
    });
    return () => {
      off();
      cancelAnimationFrame(frame);
    };
  }, [kind]);

  useLayoutEffect(() => {
    const el = scroller.current;
    if (el && atEnd.current) el.scrollTop = el.scrollHeight;
  }, [lines]);

  return (
    <div className="output">
      <div className="output-toolbar">
        {kind !== 'nativeLog' && (
          <button className="toolbar-button" title="Open Log File" aria-label="Open Log File" onClick={() => command('dockside.openRunLog', kind)}>
            <Icon name="go-to-file" />
          </button>
        )}
        <button className="toolbar-button" title="Show in a Terminal" aria-label="Show in a Terminal" onClick={() => command('dockside.openOutputInTerminal', kind)}>
          <Icon name="terminal" />
        </button>
      </div>
      <div
        className="output-text"
        ref={scroller}
        tabIndex={0}
        onScroll={(e) => {
          const el = e.currentTarget;
          atEnd.current = el.scrollHeight - el.scrollTop - el.clientHeight < 4;
        }}
      >
        {lines.map((line, i) => <LineView key={i} line={line} />)}
      </div>
    </div>
  );
}

const LineView = memo(function LineView({ line }: { line: Line }) {
  return <div className="output-line">{line.length ? line.map((s, i) => <SpanView key={i} span={s} />) : ' '}</div>;
});

function SpanView({ span }: { span: Span }) {
  const s = span.style;
  if (!s.fg && !s.bg && !s.bold && !s.dim && !s.italic && !s.underline) return <>{span.text}</>;
  return (
    <span style={{
      color: s.fg,
      background: s.bg,
      fontWeight: s.bold ? 'bold' : undefined,
      opacity: s.dim ? 0.7 : undefined,
      fontStyle: s.italic ? 'italic' : undefined,
      textDecoration: s.underline ? 'underline' : undefined,
    }}>{span.text}</span>
  );
}
