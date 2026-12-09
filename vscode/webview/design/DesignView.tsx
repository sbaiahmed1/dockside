// The Design tab (docs/vscode/inspect/design-overlay.md; the plugin's DesignPanel): lay a design over the device, for
// this screen or every screen, from an image file, a pasted picture or a Figma frame; Overlay with an opacity, or
// Difference. The device view draws it; the designs stay in .dockside/design.
import { useEffect, useRef, useState } from 'react';
import type { DesignState } from '../../src/protocol/generated';
import { command, on, onRaw, request } from '../bus';
import { Icon } from '../Toolbar';
import { statusText, targetKey } from './design';
import { pastedImage } from './layer';

export function DesignView({ active }: { active: boolean }) {
  const [state, setState] = useState<DesignState>();
  const [everyScreen, setEveryScreen] = useState(false);
  const [note, setNote] = useState<string>();
  const [opacity, setOpacity] = useState<number>();
  const root = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const offs = [
      on('design/changed', (s) => {
        setState(s);
        setNote(undefined);
      }),
      onRaw('view/designStatus', (p) => {
        setNote((p as { text: string }).text);
        root.current?.focus();
      }),
    ];
    void request('design.state', {}).then(setState, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);
  useEffect(() => setNote(undefined), [everyScreen]);
  useEffect(() => {
    if (active) root.current?.focus();
  }, [active]);

  const report = (p: Promise<unknown>) => void p.catch((e: Error) => setNote(e.message));
  const paste = async (data: DataTransfer | null) => {
    const image = await pastedImage(data);
    if (!image) {
      setNote('The clipboard holds no image. In Figma: select the frame, then Copy as PNG (⇧⌘C).');
      return;
    }
    report(request('design.setImage', { everyScreen, imageBase64: image }));
  };
  // With nothing editable focused, Chromium fires `paste` at the body (VS Code's ⌘V runs the webview's paste command),
  // so the tab listens on the document while it is shown; a paste into a text field stays the field's.
  const pasteRef = useRef(paste);
  pasteRef.current = paste;
  useEffect(() => {
    if (!active) return;
    const onPaste = (e: ClipboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (target?.closest('input, textarea, [contenteditable="true"]')) return;
      e.preventDefault();
      void pasteRef.current(e.clipboardData);
    };
    document.addEventListener('paste', onPaste);
    return () => document.removeEventListener('paste', onPaste);
  }, [active]);

  const settings = state?.settings;
  const key = targetKey(state, everyScreen);
  const overlay = (settings?.mode ?? 'OVERLAY') === 'OVERLAY';
  const shownOpacity = opacity ?? Math.round((settings?.opacity ?? 0.5) * 100);
  return (
    <div className="design" ref={root} tabIndex={-1}>
      <p className="muted">Lay a design over the device: scaled to the screen's width, from the top.</p>
      <div className="design-row" role="radiogroup" aria-label="The design is for">
        <span>For:</span>
        <label><input type="radio" name="design-for" checked={!everyScreen} onChange={() => setEveryScreen(false)} /> This screen</label>
        <label><input type="radio" name="design-for" checked={everyScreen} onChange={() => setEveryScreen(true)} /> Every screen</label>
      </div>
      <div className="design-row">
        <button onClick={() => command('dockside.design.chooseImage', everyScreen)}><Icon name="file-media" /> Choose Image…</button>
        <button title="From the clipboard: in Figma, select the frame and use Copy as PNG (⇧⌘C)" onClick={() => {
          root.current?.focus();
          setNote(`Press ${navigator.platform.startsWith('Mac') ? '⌘V' : 'Ctrl+V'} to paste the picture.`);
        }}><Icon name="clippy" /> Paste Image</button>
        <button title="Render a frame from its Figma link (needs a Figma personal access token)"
          onClick={() => command('dockside.design.figmaFrame', everyScreen)}>Figma Frame…</button>
        <button disabled={!key || !settings || !(key in settings.designs)} onClick={() => key && report(request('design.remove', { key }))}>
          <Icon name="trash" /> Remove
        </button>
      </div>
      <div className="design-row">
        <label><input type="checkbox" checked={settings?.visible ?? true} onChange={(e) => report(request('design.setVisible', { visible: e.target.checked }))} /> Show the design</label>
      </div>
      <div className="design-row" role="radiogroup" aria-label="How the design is drawn">
        <label><input type="radio" name="design-mode" checked={overlay} onChange={() => report(request('design.setMode', { mode: 'OVERLAY' }))} /> Overlay</label>
        <label><input type="radio" name="design-mode" checked={!overlay} onChange={() => report(request('design.setMode', { mode: 'DIFFERENCE' }))} /> Difference (black where they match)</label>
      </div>
      <div className="design-row">
        <label htmlFor="design-opacity">Opacity:</label>
        <input id="design-opacity" type="range" min={5} max={100} value={shownOpacity} disabled={!overlay}
          onChange={(e) => setOpacity(Number(e.target.value))}
          onPointerUp={() => commitOpacity()} onKeyUp={() => commitOpacity()} />
        <span className="muted">{shownOpacity} %</span>
      </div>
      <p className="design-status" role="status">{note ?? statusText(state, everyScreen)}</p>
    </div>
  );

  function commitOpacity() {
    if (opacity === undefined) return;
    const value = opacity / 100;
    setOpacity(undefined);
    report(request('design.setOpacity', { opacity: value }));
  }
}
