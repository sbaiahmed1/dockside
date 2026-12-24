// The device side of the panel: the device picker, the app's toolbar (run, stop, reload), the screen's toolbar
// (hardware buttons, rotation), the screen from the frame socket with touch and keyboard input, and a status
// line. The webview counterpart of the plugin's DevicePanel and DeviceScreen.
import { useCallback, useEffect, useRef, useState } from 'react';
import type { A11yState, Button, DesignShown, Device, EditShortcut, FlavorState, InspectResult, Key, LayoutOverlay, MetroStatus, Rect, RunStatus, Session, TouchAreas } from '../../src/protocol/generated';
import type { PanelVisible } from '../../src/webview-messages';
import { command, config, on, onRaw, pageState, request, requestRaw, savePageState } from '../bus';
import { cssFilter, isVisionMode, matrixValues, VISION_MODES, type VisionMode } from './colorVision';
import { RouteBar } from '../router/RouteBar';
import { DeviceSettingsPopover } from './DeviceSettingsPopover';
import { Icon, ToolbarButton } from '../Toolbar';
import { type DecodedFrame, FrameSocket } from './frames';
import { useFileDrop } from './drop';
import { HierarchyMenu } from './HierarchyMenu';
import { InputOrder } from './inputOrder';
import { type Box, Latest, pickNote, placeRect } from './inspect';
import { LayoutLayer } from '../style/LayoutLayer';
import { type DesignLayer, drawDesign, loadDesign } from '../design/layer';
import { areaLabel, grown, small } from '../../src/animation/speeds';
import { FADE_MS, fading, type ShownOutline } from '../../src/perf/charts';

const INSPECT_HINT = 'Click an element on the device to open its code. Right-click lists every component under it.';

const SPECIAL_KEYS: Record<string, Key> = {
  Enter: 'enter', Escape: 'escape', Backspace: 'backspace', Tab: 'tab', Delete: 'delete',
  ArrowRight: 'arrowRight', ArrowLeft: 'arrowLeft', ArrowDown: 'arrowDown', ArrowUp: 'arrowUp',
};

/** ⌘ and these, for the app's text field: the extension has the Mac's clipboard. */
const EDIT_KEYS: Record<string, EditShortcut> = { a: 'selectAll', c: 'copy', x: 'cut', v: 'paste' };

interface Placed {
  /** The displayed screen, in CSS pixels of the canvas. */
  x: number;
  y: number;
  width: number;
  height: number;
}

export function DeviceView() {
  const [selected, setSelected] = useState<Device | undefined>();
  const [session, setSession] = useState<Session | undefined>();
  const [activity, setActivity] = useState<string | undefined>();
  const [hasFrame, setHasFrame] = useState(false);
  const [run, setRun] = useState<RunStatus>({ state: 'idle' });
  const [metro, setMetro] = useState<MetroStatus>({ state: 'stopped', external: false });
  const [flavor, setFlavor] = useState<FlavorState | undefined>();
  const [mirror, setMirror] = useState<Session | undefined>();
  /** Why the mirror no longer shows what the main device does, when it does not. */
  const [outOfSync, setOutOfSync] = useState<string | undefined>();
  /** A Maestro flow being recorded from this view's input. */
  const [testRecording, setTestRecording] = useState<{ recording: boolean; steps: number }>({ recording: false, steps: 0 });
  const mirrorId = mirror?.device.id;
  useEffect(() => {
    setOutOfSync(undefined);
    if (mirrorId) void request('mirror.getSync', {}).then((e) => setOutOfSync(e.inSync ? undefined : e.reason ?? undefined), () => undefined);
  }, [mirrorId]);
  const [panelVisible, setPanelVisible] = useState(true);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [inspecting, setInspecting] = useState(false);
  /** Under the pointer, or picked, while Inspect is on. */
  const [hoverRect, setHoverRect] = useState<Rect | undefined>();
  /** An agent's rn_inspect_at, while Inspect is on. */
  const [shownRect, setShownRect] = useState<Rect | undefined>();
  /** Selected from the editor's cursor or the Components tree, while Inspect is off. */
  const [selectedRect, setSelectedRect] = useState<Rect | undefined>();
  const [note, setNote] = useState<string | undefined>();
  const screenBox = useRef<HTMLDivElement>(null);
  const dropping = useFileDrop(screenBox);
  /** The Layout overlay: on, and what it shows. */
  const [layout, setLayout] = useState<{ on: boolean; overlay?: LayoutOverlay }>({ on: false });
  const [preview, setPreview] = useState<string>();
  const [menu, setMenu] = useState<{ x: number; y: number; result: InspectResult } | undefined>();
  /** Outline Issues on Device: every issue of the last audit with a place on the screen. */
  const [a11yBoxes, setA11yBoxes] = useState<A11yBox[]>([]);
  const [vision, setVision] = useState<VisionMode>(() => { const v = pageState().vision; return isVisionMode(v) ? v : 'normal'; });
  /** The Design tab's design for the screen shown, while it is shown. */
  const design = useDesign();
  const renders = useRenderOutlines();
  /** The Animations tab's touch areas, while shown. */
  const [touch, setTouch] = useState<TouchAreas>();
  /** A screen recording is running (from here, the palette or an agent's rn_record). */
  const [recording, setRecording] = useState(false);
  const inspectingNow = useRef(false);
  const hover = useRef(new Latest<{ x: number; y: number } | null>((p) =>
    request('inspector.hover', p ?? {}).then((r) => { if (inspectingNow.current) setHoverRect(r.highlight ?? undefined); })));

  useEffect(() => {
    void request('device.getState', {}).then((s) => {
      setSelected(s.selected);
      setSession(s.session);
      setActivity(s.activity);
      setMirror(s.mirror);
    });
    const offs = [
      on('device/selected', (e) => setSelected(e.device)),
      on('device/session', (e) => {
        setSession(e.session);
        if (!e.session) setHasFrame(false);
      }),
      on('device/activity', (e) => setActivity(e.text)),
      on('device/mirror', (e) => setMirror(e.session)),
      onRaw('view/visible', (e) => setPanelVisible((e as PanelVisible).visible)),
      on('run/state', setRun),
      on('metro/state', setMetro),
      on('flavor/changed', setFlavor),
      on('inspector/mode', (e) => modeChanged(e.on)),
      on('inspector/shown', (e) => setShownRect(e.rect ?? undefined)),
      on('inspector/highlight', (e) => setSelectedRect(e.rect ?? undefined)),
      on('layout/overlay', (e) => setLayout({ on: e.on, overlay: e.overlay ?? undefined })),
      on('preview/open', (e) => setPreview(e.preview?.title)),
      on('a11y/result', (e) => setA11yBoxes(boxesOf(e))),
      on('touchAreas/list', setTouch),
      on('recording/state', (e) => setRecording(e.recording)),
      on('mirror/sync', (e) => setOutOfSync(e.inSync ? undefined : e.reason ?? 'the mirror shows another screen')),
      on('test/recording', (e) => setTestRecording({ recording: e.recording, steps: e.steps ?? 0 })),
    ];
    void request('recording.getState', {}).then((e) => setRecording(e.recording), () => undefined);
    void request('test.getState', {}).then((e) => setTestRecording({ recording: e.recording, steps: e.steps ?? 0 }), () => undefined);
    void request('animation.state', {}).then((s) => setTouch(s.touchAreas), () => undefined);
    void request('a11y.get', {}).then((e) => setA11yBoxes(boxesOf(e)), () => undefined);
    void request('preview.getOpen', {}).then((e) => setPreview(e.preview?.title), () => undefined);
    void request('layout.getState', {}).then((e) => setLayout({ on: e.on, overlay: e.overlay ?? undefined }), () => undefined);
    void request('inspector.getState', {}).then((s) => modeChanged(s.on), () => undefined);
    void request('flavor.list', {}).then(setFlavor, () => undefined);
    void request('run.getState', {}).then((s) => {
      setRun(s.run);
      setMetro(s.metro);
    }, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);
  const order = useRef(new InputOrder());
  const onKeyDown = (e: React.KeyboardEvent) => {
    const edit = e.metaKey && !e.ctrlKey && !e.altKey && !e.shiftKey ? EDIT_KEYS[e.key.toLowerCase()] : undefined;
    if (edit) {
      // VS Code would run its own command for it too.
      e.preventDefault();
      e.stopPropagation();
      if (!e.repeat) order.current.sent(requestRaw('view.editOnDevice', { key: edit }));
      return;
    }
    if (e.metaKey || e.ctrlKey) return;
    const key = SPECIAL_KEYS[e.key];
    if (key) order.current.sent(request('device.key', { key }));
    else if (e.key.length === 1) order.current.sent(request('device.key', { text: e.key }));
    else return;
    e.preventDefault();
  };

  const closeSettings = useCallback(() => setSettingsOpen(false), []);
  const closeMenu = useCallback(() => setMenu(undefined), []);

  function modeChanged(on: boolean) {
    inspectingNow.current = on;
    setInspecting(on);
    if (on) setNote(INSPECT_HINT);
    else {
      hover.current.clear();
      setHoverRect(undefined);
      setShownRect(undefined);
      setNote((n) => (n === INSPECT_HINT ? undefined : n));
    }
  }
  const setMode = (on: boolean) => void request('inspector.setMode', { on }).then((s) => modeChanged(s.on), () => undefined);

  /** A click opens the closest component's code; a right-click ([menuAt]) lists them all. Both select it in Styles. */
  const pick = async (point: { x: number; y: number }, menuAt?: { x: number; y: number }) => {
    const answer = await request('inspector.inspectAt', { ...point, select: true }).catch(() => undefined);
    if (!answer) return;
    const result = { ...answer, components: answer.components ?? [] };
    setHoverRect(result.highlight ?? undefined);
    if (menuAt && result.components.length) {
      setMenu({ ...menuAt, result });
      return;
    }
    const target = result.primary !== undefined && result.primary !== null ? result.components[result.primary] : undefined;
    const opened = target?.location
      ? (await request('inspector.open', { name: target.name, location: target.location }).catch(() => ({ opened: false }))).opened
      : false;
    // As the plugin: a pick ends Inspect, unless nothing was found (the app is not connected).
    if (result.components.length) setMode(false);
    setNote(pickNote(result, opened));
  };
  const press = (button: Button) => void request('device.button', { button }).catch(() => undefined);
  const rotate = (turns: number) => void request('device.rotate', { turns }).catch(() => undefined);
  const off = !!selected && !selected.running && !session && !activity;

  const message = activity
    ?? (!selected ? undefined : session?.state === 'failed' ? session.message ?? `Could not show ${selected.name}.`
      : !hasFrame ? `Connecting to ${selected.name}…` : undefined);
  const caps = session?.state === 'streaming' ? session.capabilities : undefined;
  const viewOnly = caps?.interactive === false;
  const has = (b: Button) => !caps || caps.buttons.includes(b);
  const hint = caps?.multiTouch ? 'Option-drag (Alt-drag) to pinch' : undefined;
  const working = run.state === 'working';
  // As the plugin's Stop: the pipeline, or a bundler (ours or reused).
  const stoppable = working || run.state === 'launched' || metro.state !== 'stopped';
  const launched = run.state === 'launched';
  const status = working ? run.step
    : run.state === 'failed' ? run.message
      : note ?? ([launched ? `${run.appId ?? 'The app'} is running.` : undefined, metroPhrase(metro)].filter(Boolean).join(' ') || undefined);
  const outline = inspecting ? hoverRect ?? shownRect : selectedRect;
  return (
    <div className="device">
      <div className="device-header">
        <button className="device-picker" title="Choose a simulator, emulator or phone" onClick={() => command('dockside.selectDevice')}>
          <Icon name="device-mobile" />
          <span className="device-name">{selected ? `${selected.name}` : 'No device'}</span>
          {selected && <span className="muted-inline">{selected.osVersion}</span>}
          <Icon name="chevron-down" />
        </button>
        {!!flavor?.flavors?.length && (
          <button className="device-picker flavor-picker" title="Choose the flavour Run App uses" onClick={() => command('dockside.selectFlavor')}>
            <Icon name="layers" />
            <span className="device-name">{flavor.selected ?? 'Flavour'}</span>
            <Icon name="chevron-down" />
          </button>
        )}
      </div>
      <div className="toolbar" role="toolbar" aria-label="App">
        <ToolbarButton icon="play" title="Run App" disabled={!selected || working} onClick={() => command('dockside.run')} />
        <ToolbarButton icon="tools" title="Rebuild and Run App" disabled={!selected} onClick={() => command('dockside.rebuildAndRun')} />
        <ToolbarButton icon="debug-stop" title="Stop" disabled={!stoppable} onClick={() => command('dockside.stop')} />
        <ToolbarButton icon="refresh" title="Reload JavaScript" disabled={!launched} onClick={() => command('dockside.reload')} />
        <ToolbarButton icon="menu" title="Open Dev Menu" disabled={!launched} onClick={() => command('dockside.openDevMenu')} />
        <span className="toolbar-separator" />
        {off
          ? <ToolbarButton icon="play-circle" title="Start Device" onClick={() => command('dockside.startDevice')} />
          : <ToolbarButton icon="debug-disconnect" title="Shut Down Device" disabled={!selected || !!activity} onClick={() => command('dockside.shutdownDevice')} />}
        <ToolbarButton icon="sync" title="Refresh Devices" onClick={() => void request('device.refresh', {}).catch(() => undefined)} />
        {mirror
          ? <ToolbarButton icon="close" title={`Stop Mirroring to ${mirror.device.name}`} onClick={() => command('dockside.stopMirror')} />
          : <ToolbarButton icon="split-horizontal" title="Mirror to Another Device" disabled={!caps?.interactive} onClick={() => command('dockside.mirrorToDevice')} />}
        {testRecording.recording
          ? <ToolbarButton icon="beaker-stop" title={`Stop Recording Test (${testRecording.steps} ${testRecording.steps === 1 ? 'step' : 'steps'}) and save it`} className="recording-stop" onClick={() => command('dockside.stopRecordingTest')} />
          : <ToolbarButton icon="beaker" title="Record Test: taps, swipes and typing on the device as a Maestro flow" disabled={!caps?.interactive} onClick={() => command('dockside.recordTest')} />}
        <ToolbarButton icon="run-all" title="Run Test…: play a Maestro flow (.maestro/*.yaml) on the device" disabled={!caps?.interactive || testRecording.recording} onClick={() => command('dockside.runTest')} />
        <ToolbarButton icon="inspect" title="Inspect Element (⌘⌥I)" checked={inspecting} disabled={!caps}
          onClick={() => setMode(!inspecting)} />
        <ToolbarButton icon="settings-gear" title="Device Settings" className="device-settings-toggle" checked={settingsOpen}
          disabled={!selected?.running} onClick={() => setSettingsOpen((o) => !o)} />
      </div>
      {settingsOpen && selected?.running && <DeviceSettingsPopover onClose={closeSettings} />}
      <div className="toolbar" role="toolbar" aria-label="Screen">
        {has('home') && <ToolbarButton icon="home" title="Home" disabled={!caps} onClick={() => press('home')} />}
        {has('back') && <ToolbarButton icon="arrow-left" title="Back" disabled={!caps} onClick={() => press('back')} />}
        {has('appSwitch') && <ToolbarButton icon="multiple-windows" title="App Switcher" disabled={!caps} onClick={() => press('appSwitch')} />}
        {session?.unfolded !== undefined && session?.unfolded !== null
          && <ToolbarButton icon="fold" title="Fold: close, half open or open the phone" onClick={() => command('dockside.foldDevice')} />}
        <ToolbarButton icon="discard" title="Rotate Left" disabled={!caps?.rotation} onClick={() => rotate(-1)} />
        <ToolbarButton icon="redo" title="Rotate Right" disabled={!caps?.rotation} onClick={() => rotate(1)} />
        <ToolbarButton icon="layout" title="Layout Overlay: outline every view, and the margin and padding of the selected one" checked={layout.on} disabled={!caps}
          onClick={() => void request('layout.setEnabled', { on: !layout.on }).then((e) => setLayout({ on: e.on, overlay: e.overlay ?? undefined }), () => undefined)} />
        <ToolbarButton icon="symbol-color" title="Show Re-renders: outline components as they re-render, with their render counts" checked={renders.on} disabled={!caps}
          onClick={() => command('dockside.toggleRenderOutlines', !renders.on)} />
        {has('lock') && <ToolbarButton icon="lock" title="Lock" disabled={!caps} onClick={() => press('lock')} />}
        {has('volumeDown') && <ToolbarButton icon="mute" title="Volume Down" disabled={!caps} onClick={() => press('volumeDown')} />}
        {has('volumeUp') && <ToolbarButton icon="unmute" title="Volume Up" disabled={!caps} onClick={() => press('volumeUp')} />}
        <span className="toolbar-separator" />
        <ToolbarButton icon="device-camera" title="Screenshot: save it and copy it to the clipboard" disabled={!hasFrame} onClick={() => command('dockside.screenshot')} />
        {recording
          ? <ToolbarButton icon="debug-stop" title="Stop Recording" className="recording-stop" onClick={() => command('dockside.stopScreenRecording')} />
          : <ToolbarButton icon="record" title="Record Screen" disabled={!hasFrame} onClick={() => command('dockside.startScreenRecording')} />}
        <ToolbarButton icon="history" title="Save Replay: the last 30 seconds of the device screen as a video" disabled={!hasFrame} onClick={() => command('dockside.saveReplay')} />
        <select className="vision-select" aria-label="Colour vision" value={vision}
          title={`How the screen looks to people who see colour differently or see less sharply: ${VISION_MODES.find((m) => m.mode === vision)!.description}`}
          onChange={(e) => {
            const mode = e.target.value as VisionMode;
            setVision(mode);
            savePageState({ vision: mode });
          }}>
          {VISION_MODES.map((m) => <option key={m.mode} value={m.mode} title={m.description}>{m.label}</option>)}
        </select>
        {viewOnly && <span className="badge" title="A cabled iPhone is shown, not controlled">View only</span>}
      </div>
      <RouteBar />
      <VisionFilters />
      <div className="device-screens">
      <div className={`device-screen${inspecting ? ' inspecting' : ''}${dropping ? ' dropping' : ''}`} ref={screenBox}>
        <Screen slot="main" session={session} visible={panelVisible} interactive={!!caps?.interactive} onFrame={setHasFrame}
          onKeyDown={onKeyDown} order={order.current} label={selected ? `${selected.name} screen` : 'Device screen'} title={inspecting ? INSPECT_HINT : hint}
          inspecting={inspecting} outline={outline} layout={layout.on ? layout.overlay : undefined} vision={vision} a11yBoxes={a11yBoxes} design={design} touch={touch?.shown ? touch : undefined} renders={renders.on ? renders.shown : undefined}
          onHover={(p) => hover.current.push(p)} onPick={(p, at) => void pick(p, at)} />
        {menu && <HierarchyMenu x={menu.x} y={menu.y} result={menu.result} onClose={closeMenu} onNote={setNote} />}
        {!selected && !activity && (
          <div className="placeholder">
            <p>No device selected.</p>
            <button onClick={() => command('dockside.selectDevice')}>Select a Device</button>
          </div>
        )}
        {message && <div className="placeholder"><p>{message}</p></div>}
      </div>
      {mirror && (
        <div className="device-screen mirror">
          <div className="mirror-title" title="Mirrored: taps and typing on the first screen are sent here too">
            {mirror.device.name}
          </div>
          <Screen slot="mirror" session={mirror} visible={panelVisible} interactive={false} label={`${mirror.device.name} screen (mirrored)`} />
          {mirror.state !== 'streaming' && (
            <div className="placeholder"><p>{mirror.state === 'failed' ? mirror.message ?? `Could not show ${mirror.device.name}.` : `Connecting to ${mirror.device.name}…`}</p></div>
          )}
          {outOfSync && (
            <div className="mirror-sync" role="alert" title={outOfSync}>
              <Icon name="warning" />
              <span className="mirror-sync-text">Out of sync: {outOfSync}</span>
              <button className="link-button" onClick={() => void request('mirror.resync', {}).catch(() => undefined)}>Resync</button>
            </div>
          )}
        </div>
      )}
      </div>
      {preview && (
        <div className="device-preview" role="status">
          <span>Preview: <b>{preview}</b></span>
          <button className="link-button" onClick={() => void request('preview.close', {}).catch(() => undefined)}>Back to App</button>
        </div>
      )}
      <div className={run.state === 'failed' ? 'device-status error' : 'device-status'} title={status}>
        {working && <Icon name="loading" spin />}
        {status}
      </div>
    </div>
  );
}

interface ScreenProps {
  slot: 'main' | 'mirror';
  session: Session | undefined;
  /** Whether the panel is in front: the stream drops to 2 fps when it is not. */
  visible: boolean;
  /** Pointer input goes to the device (off for a view-only iPhone and for the mirror). */
  interactive: boolean;
  label: string;
  title?: string;
  onFrame?: (has: boolean) => void;
  onKeyDown?: (e: React.KeyboardEvent) => void;
  /** Holds touches back until the keys before them have arrived. */
  order?: InputOrder;
  /** Inspect Element: the pointer inspects instead of touching the device. */
  inspecting?: boolean;
  /** Drawn over the screen, in fractions of the app's root view. */
  outline?: Rect;
  /** The Layout overlay, drawn under the outline. */
  layout?: LayoutOverlay;
  /** The screen as people with this vision see it. */
  vision?: VisionMode;
  /** The accessibility issues outlined on the device. */
  a11yBoxes?: A11yBox[];
  /** The Design tab's design, drawn over the frames. */
  design?: DesignLayer;
  /** The Animations tab's touch areas. */
  touch?: TouchAreas;
  /** Components that just re-rendered (Show Re-renders), fading. */
  renders?: { outline: ShownOutline; opacity: number }[];
  onHover?: (point: { x: number; y: number } | null) => void;
  onPick?: (point: { x: number; y: number }, menuAt?: { x: number; y: number }) => void;
}

/** One device screen: frames from the frame socket's slot drawn on a canvas, and touch input back. */
function Screen({ slot, session, visible, interactive, label, title, onFrame, onKeyDown, order, inspecting = false, outline, layout, vision = 'normal', a11yBoxes = [], design, touch, renders, onHover, onPick }: ScreenProps) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const socket = useRef<FrameSocket | undefined>(undefined);
  const placed = useRef<Placed | undefined>(undefined);
  const shown = useRef(visible);
  const [hasFrame, setHasFrame] = useState(false);
  /** Where the screen is drawn in the canvas's parent, for the outline. */
  const [box, setBox] = useState<Box | undefined>();
  const inspectHandlers = useRef({ onHover, onPick });
  inspectHandlers.current = { onHover, onPick };
  const designRef = useRef(design);
  /** Draws the last frame again (the design changed). */
  const redraw = useRef(() => undefined as void);
  useEffect(() => {
    designRef.current = design;
    redraw.current();
  }, [design]);

  useEffect(() => {
    if (!session) setHasFrame(false);
  }, [session]);
  useEffect(() => onFrame?.(hasFrame), [hasFrame]);

  const sendVisible = () => socket.current?.send({ t: 'visible', v: shown.current && document.visibilityState === 'visible' });
  useEffect(() => {
    shown.current = visible;
    sendVisible();
  }, [visible]);

  useEffect(() => {
    const el = canvas.current;
    if (!el || !config.frames) return;
    const ctx = el.getContext('2d')!;
    let latest: DecodedFrame | undefined;
    let drawn = true;
    let raf = 0;
    redraw.current = () => {
      drawn = false;
    };

    const draw = () => {
      raf = requestAnimationFrame(draw);
      if (drawn || !latest) return;
      drawn = true;
      const dpr = window.devicePixelRatio || 1;
      const w = Math.round(el.clientWidth * dpr);
      const h = Math.round(el.clientHeight * dpr);
      if (el.width !== w || el.height !== h) {
        el.width = w;
        el.height = h;
      }
      const f = latest;
      const turned = f.rotation % 2 === 1;
      const shownW = turned ? f.bitmap.height : f.bitmap.width;
      const shownH = turned ? f.bitmap.width : f.bitmap.height;
      const scale = Math.min(w / shownW, h / shownH);
      const dw = shownW * scale;
      const dh = shownH * scale;
      const dx = (w - dw) / 2;
      const dy = (h - dh) / 2;
      placed.current = { x: dx / dpr, y: dy / dpr, width: dw / dpr, height: dh / dpr };
      const next = { left: el.offsetLeft + dx / dpr, top: el.offsetTop + dy / dpr, width: dw / dpr, height: dh / dpr };
      setBox((b) => (b && b.left === next.left && b.top === next.top && b.width === next.width && b.height === next.height ? b : next));
      ctx.clearRect(0, 0, w, h);
      ctx.save();
      ctx.translate(dx + dw / 2, dy + dh / 2);
      ctx.rotate((Math.PI / 2) * f.rotation);
      const iw = (turned ? dh : dw);
      const ih = (turned ? dw : dh);
      ctx.drawImage(f.bitmap, -iw / 2, -ih / 2, iw, ih);
      ctx.restore();
      if (designRef.current) drawDesign(ctx, designRef.current, { x: dx, y: dy, width: dw, height: dh });
    };
    raf = requestAnimationFrame(draw);

    const viewport = () => {
      if (slot !== 'main') return;
      const dpr = window.devicePixelRatio || 1;
      socket.current?.send({ t: 'viewport', w: Math.round(el.clientWidth * dpr), h: Math.round(el.clientHeight * dpr) });
    };
    const url = `ws://127.0.0.1:${config.frames.port}/frames/${slot}?key=${encodeURIComponent(config.frames.key)}`;
    socket.current = new FrameSocket(
      url,
      (frame) => {
        latest?.bitmap.close();
        latest = frame;
        drawn = false;
        setHasFrame(true);
      },
      () => {
        viewport();
        sendVisible();
      },
    );
    let resizeTimer = 0;
    const resized = new ResizeObserver(() => {
      drawn = false;
      clearTimeout(resizeTimer);
      resizeTimer = window.setTimeout(viewport, 150);
    });
    resized.observe(el);
    document.addEventListener('visibilitychange', sendVisible);
    return () => {
      cancelAnimationFrame(raf);
      resized.disconnect();
      document.removeEventListener('visibilitychange', sendVisible);
      socket.current?.close();
      latest?.bitmap.close();
    };
  }, []);

  // Pointer input: fractions of the screen as displayed (the daemon maps rotation).
  useEffect(() => {
    const el = canvas.current;
    if (!el) return;
    if (inspecting) return inspect(el);
    if (!interactive) return;
    let down = false;
    let pinch = false;
    let move: { x: number; y: number } | undefined;
    let moveFrame = 0;
    const at = (e: PointerEvent) => {
      const p = placed.current;
      if (!p) return undefined;
      const r = el.getBoundingClientRect();
      return { x: clamp((e.clientX - r.left - p.x) / p.width), y: clamp((e.clientY - r.top - p.y) / p.height) };
    };
    const send = (phase: 'down' | 'move' | 'up', point: { x: number; y: number }) => {
      const points = pinch ? [point, { x: 1 - point.x, y: 1 - point.y }] : [point];
      const touch = () => socket.current?.send({ t: 'touch', phase, points });
      if (order) order.touch(touch);
      else touch();
    };
    const onDown = (e: PointerEvent) => {
      const p = at(e);
      if (!p || e.button !== 0) return;
      el.focus();
      el.setPointerCapture(e.pointerId);
      down = true;
      pinch = e.altKey && !!session?.capabilities.multiTouch;
      send('down', p);
    };
    const onMove = (e: PointerEvent) => {
      if (!down) return;
      move = at(e);
      if (!moveFrame) {
        moveFrame = requestAnimationFrame(() => {
          moveFrame = 0;
          if (move && down) send('move', move);
        });
      }
    };
    const onUp = (e: PointerEvent) => {
      if (!down) return;
      down = false;
      const p = at(e) ?? move;
      if (p) send('up', p);
    };
    el.addEventListener('pointerdown', onDown);
    el.addEventListener('pointermove', onMove);
    el.addEventListener('pointerup', onUp);
    el.addEventListener('pointercancel', onUp);
    return () => {
      el.removeEventListener('pointerdown', onDown);
      el.removeEventListener('pointermove', onMove);
      el.removeEventListener('pointerup', onUp);
      el.removeEventListener('pointercancel', onUp);
    };
  }, [session, interactive, inspecting]);

  /** Inspect mode's pointer: moves outline what is under it, a click picks it, a right-click lists the hierarchy. */
  const inspect = (el: HTMLCanvasElement) => {
    const at = (e: MouseEvent) => {
      const p = placed.current;
      if (!p) return undefined;
      const r = el.getBoundingClientRect();
      const x = (e.clientX - r.left - p.x) / p.width;
      const y = (e.clientY - r.top - p.y) / p.height;
      return x < 0 || x > 1 || y < 0 || y > 1 ? undefined : { x, y };
    };
    const onMove = (e: PointerEvent) => inspectHandlers.current.onHover?.(at(e) ?? null);
    const onLeave = () => inspectHandlers.current.onHover?.(null);
    const onDown = (e: PointerEvent) => {
      const p = at(e);
      if (p && e.button === 0) inspectHandlers.current.onPick?.(p);
    };
    const onMenu = (e: MouseEvent) => {
      e.preventDefault();
      const p = at(e);
      if (p) inspectHandlers.current.onPick?.(p, { x: e.clientX, y: e.clientY });
    };
    el.addEventListener('pointermove', onMove);
    el.addEventListener('pointerleave', onLeave);
    el.addEventListener('pointerdown', onDown);
    el.addEventListener('contextmenu', onMenu);
    return () => {
      el.removeEventListener('pointermove', onMove);
      el.removeEventListener('pointerleave', onLeave);
      el.removeEventListener('pointerdown', onDown);
      el.removeEventListener('contextmenu', onMenu);
    };
  };

  return (
    <>
      <canvas ref={canvas} tabIndex={interactive ? 0 : -1} onKeyDown={interactive ? onKeyDown : undefined} aria-label={label} title={title}
        style={{ visibility: hasFrame && session ? 'visible' : 'hidden', filter: cssFilter(vision, box?.width ?? 0) }} />
      {layout && box && hasFrame && session && <LayoutLayer overlay={layout} screen={box} />}
      {touch && box && hasFrame && session && touch.areas.map((a) => {
        const kind = !a.enabled ? 'disabled' : small(a, touch.minimum) ? 'small' : 'normal';
        return (
          <div key={a.id}>
            <div className={`touch-hit ${kind}${grown(a) ? ' grown' : ''}`} style={placeRect(a.hit, box)}><span>{areaLabel(a, touch.minimum)}</span></div>
            {grown(a) && <div className={`touch-frame ${kind}`} style={placeRect(a.frame, box)} />}
          </div>
        );
      })}
      {box && hasFrame && session && a11yBoxes.map((b) => (
        <div key={b.number} className={`a11y-box ${b.severity}`} style={placeRect(b.rect, box)}><span>{b.number}</span></div>
      ))}
      {renders && box && hasFrame && session && renders.map(({ outline: o, opacity }, i) => (
        <div key={`${o.at}-${i}`} className="render-outline" style={{ ...placeRect(o, box), opacity }}>
          {o.width * box.width > 40 && o.height * box.height > 12 && <span>{`${o.name} ×${o.count}`}</span>}
        </div>
      ))}
      {outline && box && hasFrame && session && <div className="inspect-outline" style={placeRect(outline, box)} />}
    </>
  );
}

/** Show Re-renders: whether it is on (perf/state), and the outlines of the last [FADE_MS], redrawn as they fade. */
function useRenderOutlines(): { on: boolean; shown: { outline: ShownOutline; opacity: number }[] } {
  const [enabled, setEnabled] = useState(false);
  const outlines = useRef<ShownOutline[]>([]);
  const [now, setNow] = useState(0);
  useEffect(() => {
    let timer: ReturnType<typeof setInterval> | undefined;
    const tick = () => {
      const t = Date.now();
      outlines.current = outlines.current.filter((o) => t - o.at < FADE_MS);
      setNow(t);
      if (!outlines.current.length && timer) {
        clearInterval(timer);
        timer = undefined;
      }
    };
    const offs = [
      on('perf/state', (s) => {
        setEnabled(s.outlines);
        if (!s.outlines) outlines.current = [];
      }),
      on('renders/outlines', (e) => {
        const at = Date.now();
        outlines.current = [...outlines.current, ...e.items.map((i) => ({ ...i, at }))].slice(-400);
        tick();
        timer ??= setInterval(tick, 50);
      }),
    ];
    void request('perf.snapshot', {}).then((s) => setEnabled(s.outlines), () => undefined);
    return () => {
      offs.forEach((off) => off());
      if (timer) clearInterval(timer);
    };
  }, []);
  return { on: enabled, shown: enabled ? fading(outlines.current, now) : [] };
}

/** The design shown on the device (`design/changed`), its file read once through `design.image`. */
function useDesign(): DesignLayer | undefined {
  const [layer, setLayer] = useState<DesignLayer>();
  useEffect(() => {
    let wanted: DesignShown | undefined;
    const pictures = new Map<string, { image: ImageBitmap; flat: ImageBitmap }>();
    const show = async (shown: DesignShown | undefined) => {
      wanted = shown;
      if (!shown) {
        setLayer(undefined);
        return;
      }
      let picture = pictures.get(shown.file);
      if (!picture) {
        const data = await request('design.image', { file: shown.file }).catch(() => undefined);
        if (!data) return;
        picture = await loadDesign(data.imageBase64).catch(() => undefined);
        if (!picture) return;
        // Only the last few designs are kept: each is a full-size picture.
        if (pictures.size >= 4) {
          const [oldest] = pictures.keys();
          pictures.get(oldest)?.image.close();
          pictures.get(oldest)?.flat.close();
          pictures.delete(oldest);
        }
        pictures.set(shown.file, picture);
      }
      if (wanted !== shown) return;
      setLayer({ file: shown.file, image: picture.image, flat: picture.flat, opacity: shown.opacity, mode: shown.mode === 'DIFFERENCE' ? 'DIFFERENCE' : 'OVERLAY' });
    };
    const off = on('design/changed', (s) => void show(s.shown ?? undefined));
    void request('design.state', {}).then((s) => show(s.shown ?? undefined), () => undefined);
    return off;
  }, []);
  return layer;
}

interface A11yBox {
  number: number;
  rect: Rect;
  severity: string;
}

/** The issues with a frame, numbered as in the Issues table, while Outline Issues on Device is on. */
function boxesOf(state: A11yState): A11yBox[] {
  if (!state.outlined || !state.result) return [];
  return state.result.issues.flatMap((i) => (i.frame ? [{ number: i.index + 1, rect: i.frame, severity: i.severity }] : []));
}

/** The colour vision filters the canvas refers to (sRGB, as the plugin works on the pixels' values). */
function VisionFilters() {
  return (
    <svg width="0" height="0" style={{ position: 'absolute' }} aria-hidden="true">
      {VISION_MODES.map(({ mode }) => {
        const values = matrixValues(mode);
        return values && (
          <filter key={mode} id={`dockside-vision-${mode}`} colorInterpolationFilters="sRGB">
            <feColorMatrix type="matrix" values={values} />
          </filter>
        );
      })}
    </svg>
  );
}

function metroPhrase(m: MetroStatus): string | undefined {
  if (m.state === 'running') return `Metro on port ${m.port}${m.external ? ' (started outside Dockside)' : ''}.`;
  if (m.state === 'starting') return `Metro starting on port ${m.port}…`;
  if (m.state === 'failed') return m.message ?? 'Metro failed.';
  return undefined;
}

function clamp(v: number): number {
  return Math.min(1, Math.max(0, v));
}
