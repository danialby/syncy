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
<button id="go">Start listening</button>
<div id="st"></div>
<script>
const room = location.pathname.split('/').pop();
const st = document.getElementById('st');
const btn = document.getElementById('go');
let target = 0.12;        // seconds of buffer we aim for (grows if audio underruns)
const MIN_TARGET = 0.08, MAX_TARGET = 0.6;
let shown = 0;
let offset = 0, bestRtt = Infinity, pingTimer = null, netEma = null;
let ctx, ws, decoder, cfg, next = 0, seq = 0, started = false, closing = false;

function setStatus(t){ st.textContent = t; }

btn.onclick = async () => {
  if (started) return;
  if (typeof AudioDecoder === 'undefined') {
    setStatus('This browser cannot decode the stream. Use an up-to-date Chrome, Edge or Safari.');
    return;
  }
  started = true; btn.style.display = 'none';
  ctx = new (window.AudioContext || window.webkitAudioContext)({ latencyHint: 'interactive' });
  await ctx.resume();
  try { await navigator.wakeLock.request('screen'); } catch (_) {}
  connect();
};

function connect() {
  setStatus('Connecting...');
  ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/' + room + '?role=listen');
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => { bestRtt = Infinity; sendPing(); clearInterval(pingTimer); pingTimer = setInterval(sendPing, 2000); };
  ws.onmessage = (ev) => {
    if (typeof ev.data === 'string') return onControl(JSON.parse(ev.data));
    onFrame(ev.data);
  };
  ws.onclose = () => { if (!closing) { setStatus('Reconnecting...'); setTimeout(connect, 2000); } };
}

function sendPing() { if (ws && ws.readyState === 1) ws.send(JSON.stringify({ type: 'ping', c: Date.now() })); }

function onControl(m) {
  if (m.type === 'pong') {
    const now = Date.now(), rtt = now - m.c;
    if (rtt <= bestRtt + 20) { if (rtt < bestRtt) bestRtt = rtt; offset = m.s - (m.c + rtt / 2); }
    return;
  }
  if (m.type === 'waiting') setStatus('Waiting for the host to start...');
  else if (m.type === 'live') setStatus('Connected');
  else if (m.type === 'ended') { setStatus('The host stopped sharing.'); resetDecoder(); }
  else if (m.type === 'config') {
    cfg = m; resetDecoder();
    if (m.codec !== 'pcm') {
      decoder = new AudioDecoder({ output: play, error: (e) => setStatus('Decoder error: ' + e.message) });
      decoder.configure({ codec: m.codec, sampleRate: m.rate, numberOfChannels: m.channels });
    }
    setStatus('Listening');
  }
}

function resetDecoder() {
  try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch (_) {}
  decoder = null; next = 0; seq = 0;
}

function onFrame(buf) {
  if (!cfg || buf.byteLength <= 8) return;
  const dv = new DataView(buf);
  const ts = Number(dv.getBigInt64(0));                // host capture time, in server-clock ms
  const net = Date.now() + offset - ts;                // capture -> arrival at this device
  if (net > -1000 && net < 20000) netEma = netEma === null ? net : netEma * 0.95 + net * 0.05;
  if (cfg.codec === 'pcm') return playPcm(new Int16Array(buf.slice(8)));
  if (!decoder || decoder.state !== 'configured') return;
  const dur = (cfg.frame || 1024) / cfg.rate * 1e6;
  decoder.decode(new EncodedAudioChunk({ type: 'key', timestamp: Math.round(seq++ * dur), data: new Uint8Array(buf, 8) }));
}

function playPcm(i16) {
  const ch = cfg.channels, n = i16.length / ch;
  const ab = ctx.createBuffer(ch, n, cfg.rate);
  for (let c = 0; c < ch; c++) {
    const f = new Float32Array(n);
    for (let k = 0; k < n; k++) f[k] = i16[k * ch + c] / 32768;
    ab.copyToChannel(f, c);
  }
  schedule(ab);
}

function play(data) {
  const ch = data.numberOfChannels, n = data.numberOfFrames;
  const ab = ctx.createBuffer(ch, n, data.sampleRate);
  for (let c = 0; c < ch; c++) {
    const tmp = new Float32Array(n);
    data.copyTo(tmp, { planeIndex: c, format: 'f32-planar' });
    ab.copyToChannel(tmp, c);
  }
  data.close();
  schedule(ab);
}

function schedule(ab) {
  const now = ctx.currentTime;
  if (next < now + 0.005) {                            // underrun: rebuffer, a bit more next time
    if (next !== 0) target = Math.min(MAX_TARGET, target + 0.04);
    next = now + target;
  }
  if (next - now > target + 0.25) return;              // fell behind: skip audio to catch up
  const src = ctx.createBufferSource();
  src.buffer = ab; src.connect(ctx.destination); src.start(next);
  next += ab.duration;
  if (++shown % 50 === 0) {
    const buf = Math.round((next - now) * 1000), nt = netEma === null ? null : Math.round(netEma);
    const out = Math.round(((ctx.outputLatency || 0) + (ctx.baseLatency || 0)) * 1000);
    setStatus('Listening - ' + cfg.codec + '\\n' + (nt === null ? '' :
      'network ' + nt + ' ms + buffer ' + buf + ' ms + device ' + out + ' ms = about ' + (nt + buf + out) + ' ms'));
  }
}
</script>`;
