export const HOME_HTML = `<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Syncy</title><body style="font-family:system-ui;padding:24px"><h2>Syncy</h2><p>Open the link or QR code from the host's app to listen.</p>`;

export const QR_HTML = `<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Syncy QR</title>
<style>body{margin:0;font-family:system-ui;text-align:center;background:#fff;color:#111}
#qr{width:min(70vw,260px);margin:12px auto 0}#qr svg{width:100%;height:auto}
small{display:block;word-break:break-all;padding:6px 12px;color:#444}</style>
<div id="qr"></div><small id="link"></small>
<script src="https://cdn.jsdelivr.net/npm/qrcode-generator@2.0.4/dist/qrcode.js"></script>
<script>
const room = location.pathname.split('/').pop();
const link = location.origin + '/l/' + room;
document.getElementById('link').textContent = link;
try {
  const q = qrcode(0, 'M'); q.addData(link); q.make();
  document.getElementById('qr').innerHTML = q.createSvgTag({ scalable: true, margin: 2 });
} catch (e) { document.getElementById('qr').textContent = 'QR unavailable - use the link below'; }
</script>`;

export const LISTENER_HTML = `<!doctype html><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Syncy</title>
<style>
body{margin:0;min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;
font-family:system-ui;background:#111;color:#eee;text-align:center;padding:24px;box-sizing:border-box}
button{font-size:22px;padding:18px 36px;border-radius:40px;border:0;background:#1db954;color:#fff}
#st{margin-top:24px;color:#aaa;min-height:2em;white-space:pre-line}
</style>
<h2>Syncy</h2>
<select id="hint" style="font-size:16px;padding:8px;margin-bottom:16px">
<option value="interactive">Audio: interactive</option><option value="0">Audio: lowest latency</option>
<option value="balanced">Audio: balanced</option><option value="playback">Audio: playback</option></select><br>
<button id="go">Start listening</button>
<div id="st"></div>
<button id="cp" style="display:none;font-size:14px;padding:8px 18px;margin-top:12px">Copy log</button>
<textarea id="lg" readonly style="display:none;width:100%;max-width:640px;height:200px;margin-top:10px;font:10px monospace;background:#000;color:#9f9"></textarea>
<script>
const room = location.pathname.split('/').pop();
const st = document.getElementById('st');
const btn = document.getElementById('go');
let target = 0.16;        // seconds of buffer we aim for (grows if audio underruns)
const MIN_TARGET = 0.10, MAX_TARGET = 0.6;
let shown = 0;
window.addEventListener && window.addEventListener('error', (e) => { try { L('JS ERROR ' + e.message); } catch (_) {} });
const lgEl = document.getElementById('lg'), cpBtn = document.getElementById('cp');
const logLines = [], t0 = performance.now();
function L(m) {
  logLines.push(((performance.now() - t0) / 1000).toFixed(1) + 's ' + m);
  if (logLines.length > 400) logLines.shift();
  lgEl.value = logLines.join('\\n'); lgEl.scrollTop = lgEl.scrollHeight;
}
cpBtn.onclick = async () => {
  try { await navigator.clipboard.writeText(logLines.join('\\n')); cpBtn.textContent = 'Copied!'; }
  catch (_) { lgEl.style.display = 'block'; lgEl.select(); cpBtn.textContent = 'Select and copy manually'; }
};
let lastRtt = -1, wst = null, underruns = 0, skips = 0, lastBuf = 0, lastArr = 0;
function newWindow() { return { n: 0, bytes: 0, sum: 0, min: 1e9, max: -1e9, gapMax: 0 }; }
wst = newWindow();
let offset = 0, bestRtt = Infinity, pingTimer = null, netEma = null;
let ctx, ws, decoder, cfg, next = 0, seq = 0, started = false, closing = false;
const tsMap = new Map(); let lateDrops = 0, lastLate = 0;

function setStatus(t){ st.textContent = t; }

btn.onclick = async () => {
  if (started) return;
  if (typeof AudioDecoder === 'undefined') {
    setStatus('This browser cannot decode the stream. Use an up-to-date Chrome, Edge or Safari.');
    return;
  }
  started = true; btn.style.display = 'none'; lgEl.style.display = 'block'; cpBtn.style.display = 'inline-block';
  L('ua ' + navigator.userAgent);
  const hv = document.getElementById('hint').value;
  ctx = new (window.AudioContext || window.webkitAudioContext)({ latencyHint: hv === '0' ? 0 : hv });
  document.getElementById('hint').style.display = 'none';
  L('latencyHint=' + hv);
  await ctx.resume();
  L('audioContext state=' + ctx.state + ' sampleRate=' + ctx.sampleRate + ' baseLatency=' + ctx.baseLatency + ' outputLatency=' + ctx.outputLatency);
  setInterval(report, 1000);
  try { await navigator.wakeLock.request('screen'); } catch (_) {}
  connect();
};

function connect() {
  setStatus('Connecting...');
  ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/' + room + '?role=listen');
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => { L('websocket open'); bestRtt = Infinity; sendPing(); clearInterval(pingTimer); pingTimer = setInterval(sendPing, 2000); };
  ws.onmessage = (ev) => {
    if (typeof ev.data === 'string') return onControl(JSON.parse(ev.data));
    onFrame(ev.data);
  };
  ws.onclose = (e) => { L('websocket closed code=' + e.code); if (!closing) { setStatus('Reconnecting...'); setTimeout(connect, 2000); } };
}

function report() {
  if (!cfg) return;
  const w = wst; wst = newWindow();
  L('rx n=' + w.n + ' (' + Math.round(w.bytes * 8 / 1000) + ' kbit) net avg=' + (w.n ? Math.round(w.sum / w.n) : '-') +
    ' min=' + (w.n ? Math.round(w.min) : '-') + ' max=' + (w.n ? Math.round(w.max) : '-') + ' ms | max gap=' + Math.round(w.gapMax) +
    ' ms | buf=' + Math.round(lastBuf) + ' ms target=' + Math.round(target * 1000) + ' underruns=' + underruns + ' skips=' + skips +
    ' | decodeQ=' + (decoder ? decoder.decodeQueueSize : '-') + ' | rtt last=' + lastRtt + ' best=' + bestRtt + ' offset=' + Math.round(offset) +
    ' | sync=' + (cfg.sync || 0) + ' lateDrops=' + lateDrops + ' | outLat=' + Math.round((ctx.outputLatency || 0) * 1000) + ' baseLat=' + Math.round((ctx.baseLatency || 0) * 1000) + ' ctx=' + ctx.state);
}

function sendPing() { if (ws && ws.readyState === 1) ws.send(JSON.stringify({ type: 'ping', c: Date.now() })); }

function onControl(m) {
  if (m.type !== 'pong') L('control ' + JSON.stringify(m));
  if (m.type === 'pong') {
    const now = Date.now(), rtt = now - m.c;
    let used = false;
    if (rtt <= bestRtt + 20) { if (rtt < bestRtt) bestRtt = rtt; offset = m.s - (m.c + rtt / 2); used = true; }
    lastRtt = rtt; L('pong rtt=' + rtt + ' ms (best ' + bestRtt + ') offset=' + Math.round(offset) + ' ms used=' + used);
    return;
  }
  if (m.type === 'waiting') setStatus('Waiting for the host to start...');
  else if (m.type === 'live') setStatus('Connected');
  else if (m.type === 'ended') { setStatus('The host stopped sharing.'); resetDecoder(); }
  else if (m.type === 'config') {
    cfg = m; resetDecoder();
    if (m.codec !== 'pcm') {
      decoder = new AudioDecoder({ output: play, error: (e) => { L('DECODER ERROR ' + e.message); setStatus('Decoder error: ' + e.message); } });
      try { decoder.configure({ codec: m.codec, sampleRate: m.rate, numberOfChannels: m.channels }); L('decoder configured ' + m.codec); }
      catch (e) { L('DECODER CONFIGURE FAILED ' + e.message); setStatus('Decoder not supported: ' + e.message); }
    }
    setStatus('Listening');
  }
}

function resetDecoder() {
  try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch (_) {}
  decoder = null; next = 0; seq = 0; tsMap.clear();
}

function onFrame(buf) {
  if (!cfg || buf.byteLength <= 8) return;
  const dv = new DataView(buf);
  const ts = Number(dv.getBigInt64(0));                // host capture time, in server-clock ms
  const net = Date.now() + offset - ts;                // capture -> arrival at this device
  const nowP = performance.now();
  if (lastArr) wst.gapMax = Math.max(wst.gapMax, nowP - lastArr);
  lastArr = nowP;
  if (bestRtt !== Infinity) { wst.n++; wst.bytes += buf.byteLength; wst.sum += net; wst.min = Math.min(wst.min, net); wst.max = Math.max(wst.max, net); }
  if (net > -1000 && net < 20000) netEma = netEma === null ? net : netEma * 0.95 + net * 0.05;
  if (cfg.codec === 'pcm') return playPcm(new Int16Array(buf.slice(8)), ts);
  if (!decoder || decoder.state !== 'configured') return;
  const dur = (cfg.frame || 1024) / cfg.rate * 1e6;
  const tsu = Math.round(seq++ * dur);
  tsMap.set(tsu, ts); if (tsMap.size > 400) tsMap.delete(tsMap.keys().next().value);
  decoder.decode(new EncodedAudioChunk({ type: 'key', timestamp: tsu, data: new Uint8Array(buf, 8) }));
}

function playPcm(i16, ts) {
  const ch = cfg.channels, n = i16.length / ch;
  const ab = ctx.createBuffer(ch, n, cfg.rate);
  for (let c = 0; c < ch; c++) {
    const f = new Float32Array(n);
    for (let k = 0; k < n; k++) f[k] = i16[k * ch + c] / 32768;
    ab.copyToChannel(f, c);
  }
  schedule(ab, ts);
}

function play(data) {
  const ch = data.numberOfChannels, n = data.numberOfFrames;
  const ab = ctx.createBuffer(ch, n, data.sampleRate);
  for (let c = 0; c < ch; c++) {
    const tmp = new Float32Array(n);
    data.copyTo(tmp, { planeIndex: c, format: 'f32-planar' });
    ab.copyToChannel(tmp, c);
  }
  const tsu = data.timestamp;
  data.close();
  schedule(ab, tsMap.get(tsu));
}

let outEma = null;
function scheduleSync(ab, ts) {
  if (ts === undefined || bestRtt === Infinity) return;      // need the clock offset first
  const now = ctx.currentTime;
  const ol = (ctx.outputLatency || 0) + (ctx.baseLatency || 0);
  outEma = outEma === null ? ol : outEma * 0.98 + ol * 0.02;  // outputLatency jitters: smooth it
  const wait = (ts + cfg.sync - (Date.now() + offset)) / 1000; // seconds until this frame should be heard
  const want = now + wait - outEma;
  let t = want;
  if (next !== 0) {
    const err = want - next;                                  // how far playback has drifted from the shared clock
    if (Math.abs(err) < 0.08) {                               // small drift: stay gapless, nudge back slowly
      t = next + Math.max(-0.0005, Math.min(0.0005, err * 0.02));
    }
  }
  if (t < now + 0.002) { lateDrops++; lastLate = -wait * 1000; next = 0; return; } // too late to be in sync
  const src = ctx.createBufferSource();
  src.buffer = ab; src.connect(ctx.destination);
  src.start(t);
  next = t + ab.duration;
  lastBuf = (t - now) * 1000;
  if (++shown % 50 === 0) {
    setStatus('Listening (synced) - ' + cfg.codec + '\\n' + 'shared delay ' + cfg.sync + ' ms | late frames dropped: ' + lateDrops +
      '\\n' + 'device output ' + Math.round(outEma * 1000) + ' ms');
  }
}

function schedule(ab, ts) {
  if (cfg && cfg.sync > 0) return scheduleSync(ab, ts);
  const now = ctx.currentTime;
  if (next < now + 0.005) {                            // underrun: rebuffer, a bit more next time
    if (next !== 0) { target = Math.min(MAX_TARGET, target + 0.04); underruns++; }
    next = now + target;
  }
  if (next - now > target + 0.2) { skips++; return; } // too far ahead: drop this 20 ms frame to catch up
  const src = ctx.createBufferSource();
  src.buffer = ab; src.connect(ctx.destination);
  src.start(next);
  next += ab.duration;
  lastBuf = (next - now) * 1000;
  if (++shown % 50 === 0) {
    const buf = Math.round((next - now) * 1000), nt = netEma === null ? null : Math.round(netEma);
    const out = Math.round(((ctx.outputLatency || 0) + (ctx.baseLatency || 0)) * 1000);
    setStatus('Listening - ' + cfg.codec + '\\n' + (nt === null ? '' :
      'network ' + nt + ' ms + buffer ' + buf + ' ms + device ' + out + ' ms = about ' + (nt + buf + out) + ' ms'));
  }
}
</script>`;
