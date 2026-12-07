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
#st{margin-top:24px;color:#aaa;min-height:2em}
</style>
<h2>Syncy</h2>
<button id="go">Start listening</button>
<div id="st"></div>
<script>
const room = location.pathname.split('/').pop();
const st = document.getElementById('st');
const btn = document.getElementById('go');
const TARGET = 0.25;      // seconds of buffer we aim for
const MAX_AHEAD = 1.2;    // drop audio if we get this far ahead
let ctx, ws, decoder, cfg, next = 0, seq = 0, started = false, closing = false;

function setStatus(t){ st.textContent = t; }

btn.onclick = async () => {
  if (started) return;
  if (typeof AudioDecoder === 'undefined') {
    setStatus('This browser cannot decode the stream. Use an up-to-date Chrome, Edge or Safari.');
    return;
  }
  started = true; btn.style.display = 'none';
  ctx = new (window.AudioContext || window.webkitAudioContext)();
  await ctx.resume();
  try { await navigator.wakeLock.request('screen'); } catch (_) {}
  connect();
};

function connect() {
  setStatus('Connecting...');
  ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/' + room + '?role=listen');
  ws.binaryType = 'arraybuffer';
  ws.onmessage = (ev) => {
    if (typeof ev.data === 'string') return onControl(JSON.parse(ev.data));
    onFrame(ev.data);
  };
  ws.onclose = () => { if (!closing) { setStatus('Reconnecting...'); setTimeout(connect, 2000); } };
}

function onControl(m) {
  if (m.type === 'waiting') setStatus('Waiting for the host to start...');
  else if (m.type === 'live') setStatus('Connected');
  else if (m.type === 'ended') { setStatus('The host stopped sharing.'); resetDecoder(); }
  else if (m.type === 'config') {
    cfg = m; resetDecoder();
    decoder = new AudioDecoder({ output: play, error: (e) => setStatus('Decoder error: ' + e.message) });
    decoder.configure({ codec: m.codec, sampleRate: m.rate, numberOfChannels: m.channels });
    setStatus('Listening');
  }
}

function resetDecoder() {
  try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch (_) {}
  decoder = null; next = 0; seq = 0;
}

function onFrame(buf) {
  if (!decoder || decoder.state !== 'configured') return;
  const dur = 1024 / cfg.rate * 1e6;
  decoder.decode(new EncodedAudioChunk({ type: 'key', timestamp: Math.round(seq++ * dur), data: buf }));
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
  const now = ctx.currentTime;
  if (next < now + 0.02) next = now + TARGET;          // underrun: rebuffer
  if (next - now > MAX_AHEAD) return;                  // too far behind: skip
  const src = ctx.createBufferSource();
  src.buffer = ab; src.connect(ctx.destination); src.start(next);
  next += ab.duration;
}
</script>`;
