package dev.dockside.timeline

import dev.dockside.network.initiatorText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date

/**
 * A timeline capture as one HTML file that opens in any browser: the replay with a scrubber, the
 * events in step with it (the ones up to the shown frame are highlighted), filters by kind, and the
 * details of each event. Nothing is loaded from the network.
 */
object BugReport {
    /** A request's call stack (paths under [root] relative to it), headers and bodies as text (credentials hidden), for bug reports and agents. Bodies are cut, after [hide]. */
    fun requestDetail(r: dev.dockside.network.NetworkRequest, root: File? = null, hide: (String) -> String = { it }): String = buildString {
        r.initiatorText(root)?.let { append("Initiator:\n").append(it).append('\n') }
        append("Request headers:\n")
        r.requestHeaders.forEach { (k, v) -> append("  $k: ${if (k.equals("authorization", true) || k.equals("cookie", true)) "(hidden)" else v}\n") }
        r.requestBody?.let { append("Request body:\n").append(hide(it).take(4000)).append('\n') }
        append("Response headers:\n")
        r.responseHeaders.forEach { (k, v) -> append("  $k: ${if (k.equals("set-cookie", true)) "(hidden)" else v}\n") }
        r.responseBody?.takeIf { !r.responseBodyBase64 }?.let { append("Response body:\n").append(hide(it).take(8000)) }
    }.trimEnd()

    /** At most this many frames a second are kept, to keep the file small enough to send. */
    private const val FPS = 5

    fun write(capture: TimelineCapture, file: File, note: String = "", requests: (String) -> String? = { null }) {
        file.parentFile?.mkdirs()
        file.writeText(html(capture, note, requests))
    }

    /** Writes [capture] to [file] with the details of the [network] requests it shows (the plugin and the daemon), for the project in [root]. */
    fun export(capture: TimelineCapture, file: File, network: List<dev.dockside.network.NetworkRequest>, note: String = "", root: File? = null) {
        val byId = network.associateBy { it.id }
        write(capture, file, note) { id -> byId[id]?.let { requestDetail(it, root) } }
    }

    fun html(capture: TimelineCapture, note: String = "", requests: (String) -> String? = { null }): String {
        val frames = buildJsonArray {
            var last: Long? = null
            for (f in capture.frames) {
                if (last != null && f.wallMillis - last < 1000 / FPS) continue
                last = f.wallMillis
                add(buildJsonObject {
                    put("t", f.wallMillis - capture.start)
                    put("src", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(f.jpeg))
                })
            }
        }
        val events = JsonArray(capture.events.map { e ->
            buildJsonObject {
                put("t", e.time - capture.start)
                e.end?.let { put("end", it - capture.start) }
                put("lane", e.lane.label)
                put("title", e.title)
                val detail = listOfNotNull(e.detail, e.requestId?.let(requests)).joinToString("\n\n")
                if (detail.isNotEmpty()) put("detail", detail)
                e.location?.let { put("where", "${it.file}:${it.line}") }
                if (e.warning) put("warn", true)
            }
        })
        val data = buildJsonObject {
            put("app", capture.app)
            put("device", capture.device)
            put("captured", SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date(capture.capturedAt)))
            put("duration", capture.end - capture.start)
            put("note", note)
            put("lanes", JsonArray(Lane.entries.map { JsonPrimitive(it.label) }))
            put("frames", frames)
            put("events", events)
        }.toString().replace("</", "<\\/")
        return TEMPLATE.replace("/*DATA*/null", data)
    }

    fun defaultName(capture: TimelineCapture): String =
        "Bug report ${capture.app.replace(Regex("[^A-Za-z0-9 _-]"), "")} ${SimpleDateFormat("yyyy-MM-dd HH.mm.ss").format(Date(capture.capturedAt))}.html"

    private val TEMPLATE = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Bug report</title>
<style>
:root { color-scheme:light dark; --bg:#f7f7f8; --panel:#fff; --text:#1d1d1f; --muted:#6e6e73; --line:#e3e3e6; --accent:#3574f0; --warn:#d9534f; --sel:#e8f0fe; }
@media (prefers-color-scheme: dark) { :root { --bg:#1e1f22; --panel:#2b2d30; --text:#dfe1e5; --muted:#9a9ca1; --line:#3c3f41; --accent:#548af7; --warn:#f0776c; --sel:#2e436e; } }
* { box-sizing:border-box; }
body { margin:0; background:var(--bg); color:var(--text); font:14px/1.4 -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; }
header { padding:16px 20px 8px; }
h1 { font-size:18px; margin:0 0 4px; }
.meta { color:var(--muted); font-size:13px; }
.note { margin-top:8px; white-space:pre-wrap; }
main { display:grid; grid-template-columns:minmax(220px, 360px) 1fr; gap:16px; padding:8px 20px 20px; }
@media (max-width: 760px) { main { grid-template-columns:1fr; padding:8px 16px 16px; } }
.player, .events { background:var(--panel); border:1px solid var(--line); border-radius:10px; padding:12px; }
.screen { width:100%; border-radius:8px; background:#000; aspect-ratio:9/19; object-fit:contain; display:block; }
.empty { display:flex; align-items:center; justify-content:center; color:#aaa; text-align:center; padding:16px; font-size:13px; }
[hidden] { display:none !important; }
.lane i.video { background:var(--muted); opacity:.45; cursor:default; }
.controls { display:flex; align-items:center; gap:8px; margin-top:10px; }
button { font:inherit; border:1px solid var(--line); background:var(--panel); color:var(--text); border-radius:6px; padding:4px 10px; cursor:pointer; }
input[type=range] { flex:1; accent-color:var(--accent); }
.time { font-variant-numeric:tabular-nums; color:var(--muted); min-width:54px; text-align:right; }
.lanes { position:relative; margin:10px 0 0 78px; }
.lane { position:relative; height:16px; border-top:1px solid var(--line); }
.lane span.name { position:absolute; left:-78px; width:74px; top:1px; font-size:10px; color:var(--muted); white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
.lane i { position:absolute; top:4px; height:8px; min-width:3px; border-radius:2px; background:var(--accent); opacity:.75; cursor:pointer; }
.lane i.warn { background:var(--warn); }
.cursor { position:absolute; top:0; bottom:0; width:2px; background:var(--text); opacity:.6; pointer-events:none; }
.filters { display:flex; flex-wrap:wrap; gap:6px; margin-bottom:8px; }
.filters label { font-size:12px; color:var(--muted); display:flex; gap:4px; align-items:center; }
.list { max-height:70vh; overflow:auto; }
.ev { display:grid; grid-template-columns:62px 92px 1fr; gap:8px; padding:4px 6px; border-radius:6px; cursor:pointer; }
.ev:hover { background:var(--sel); }
.ev.future { opacity:.45; }
.ev.current { background:var(--sel); }
.ev .t { font-variant-numeric:tabular-nums; color:var(--muted); }
.ev .l { color:var(--muted); font-size:12px; }
.ev.warn .title { color:var(--warn); }
.ev .title { overflow-wrap:anywhere; }
.detail { grid-column:1 / -1; white-space:pre-wrap; font:12px/1.4 ui-monospace, Menlo, monospace; background:var(--bg); border-radius:6px; padding:8px; margin:4px 0; overflow-wrap:anywhere; }
</style>
</head>
<body>
<header><h1 id="title"></h1><div class="meta" id="meta"></div><div class="note" id="note"></div></header>
<main>
  <section class="player">
    <img id="screen" class="screen" alt="Device screen">
    <div id="novideo" class="screen empty" hidden></div>
    <div class="controls"><button id="play">Play</button><input id="seek" type="range" min="0" step="10"><span class="time" id="time"></span></div>
    <div class="lanes" id="lanes"><div class="cursor" id="cursor"></div></div>
  </section>
  <section class="events">
    <div class="filters" id="filters"></div>
    <div class="list" id="list"></div>
  </section>
</main>
<script>
const D = /*DATA*/null;
const ${'$'} = (id) => document.getElementById(id);
const fmt = (ms) => (ms / 1000).toFixed(1) + " s";
${'$'}("title").textContent = "Bug report: " + D.app;
${'$'}("meta").textContent = D.device + " · captured " + D.captured + " · " + fmt(D.duration) + " · " + D.events.length + " events";
${'$'}("note").textContent = D.note || "";
const seek = ${'$'}("seek"); seek.max = D.duration;
let now = D.frames.length ? D.frames[D.frames.length - 1].t : D.duration, timer = null;
const hidden = new Set();
const first = D.frames.length ? D.frames[0].t : null, last = D.frames.length ? D.frames[D.frames.length - 1].t : null;
// The screen takes the shape of the device (a phone, a tablet, landscape).
${'$'}("screen").onload = (e) => { const r = e.target.naturalWidth + " / " + e.target.naturalHeight; ${'$'}("screen").style.aspectRatio = r; ${'$'}("novideo").style.aspectRatio = r; };
if (first !== null) {
  // Where the capture has video: the device may have started streaming partway through.
  const lane = document.createElement("div"); lane.className = "lane";
  const n = document.createElement("span"); n.className = "name"; n.textContent = "Video"; lane.append(n);
  const i = document.createElement("i"); i.className = "video";
  i.style.left = (100 * first / D.duration) + "%"; i.style.width = Math.max(0.3, 100 * (last - first) / D.duration) + "%";
  i.title = "Video from " + fmt(first) + " to " + fmt(last);
  lane.append(i); ${'$'}("lanes").append(lane);
}
D.lanes.forEach((name) => {
  const l = document.createElement("label");
  const c = document.createElement("input"); c.type = "checkbox"; c.checked = true;
  c.onchange = () => { c.checked ? hidden.delete(name) : hidden.add(name); renderList(); };
  l.append(c, name); ${'$'}("filters").append(l);
  const lane = document.createElement("div"); lane.className = "lane";
  const n = document.createElement("span"); n.className = "name"; n.textContent = name; lane.append(n);
  D.events.filter((e) => e.lane === name).forEach((e) => {
    const i = document.createElement("i");
    i.style.left = (100 * e.t / D.duration) + "%";
    if (e.end) i.style.width = Math.max(0.3, 100 * (e.end - e.t) / D.duration) + "%";
    if (e.warn) i.className = "warn";
    i.title = fmt(e.t) + "  " + e.title;
    i.onclick = () => show(e.t);
    lane.append(i);
  });
  ${'$'}("lanes").append(lane);
});
const items = D.events.map((e) => {
  const row = document.createElement("div"); row.className = "ev" + (e.warn ? " warn" : "");
  const t = document.createElement("span"); t.className = "t"; t.textContent = fmt(e.t);
  const l = document.createElement("span"); l.className = "l"; l.textContent = e.lane;
  const title = document.createElement("span"); title.className = "title"; title.textContent = e.title + (e.where ? "  (" + e.where + ")" : "");
  row.append(t, l, title);
  let open = null;
  row.onclick = () => {
    show(e.t);
    if (open) { open.remove(); open = null; return; }
    if (e.detail) { open = document.createElement("div"); open.className = "detail"; open.textContent = e.detail; row.append(open); }
  };
  return { e, row };
});
function renderList() { const list = ${'$'}("list"); list.replaceChildren(...items.filter((x) => !hidden.has(x.e.lane)).map((x) => x.row)); mark(); }
function frameAt(t) { let f = null; for (const x of D.frames) { if (x.t <= t) f = x; else break; } return f; }
function mark() {
  let current = null;
  for (const x of items) { x.row.classList.toggle("future", x.e.t > now); x.row.classList.remove("current"); if (x.e.t <= now && !hidden.has(x.e.lane)) current = x; }
  if (current) current.row.classList.add("current");
}
function show(t) {
  now = Math.max(0, Math.min(D.duration, t)); seek.value = now;
  ${'$'}("time").textContent = fmt(now);
  ${'$'}("cursor").style.left = (100 * now / D.duration) + "%";
  const f = frameAt(now);
  const img = ${'$'}("screen"), none = ${'$'}("novideo");
  // Before the first frame there is nothing to show: say so instead of a frozen picture.
  if (f) { if (img.getAttribute("src") !== f.src) img.src = f.src; }
  else none.textContent = first === null ? "No video in this capture" : "No video before " + fmt(first) + ": the device was not on screen yet";
  img.hidden = !f; none.hidden = !!f;
  mark();
}
seek.oninput = () => show(+seek.value);
${'$'}("play").onclick = () => {
  if (timer) { clearInterval(timer); timer = null; ${'$'}("play").textContent = "Play"; return; }
  // Opened on the last frame: Play starts from the beginning (within half a second of the end counts as the end).
  if (now >= Math.min(D.duration, last === null ? D.duration : last) - 500) show(0);
  ${'$'}("play").textContent = "Pause";
  timer = setInterval(() => { if (now >= D.duration) { ${'$'}("play").click(); return; } show(now + 100); }, 100);
};
renderList(); show(now);
</script>
</body>
</html>
""".trimIndent()
}
