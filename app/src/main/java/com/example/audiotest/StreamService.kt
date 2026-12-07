package com.example.audiotest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/**
 * Captures other apps' audio, encodes it as AAC-LC (ADTS frames) and
 * sends it to the relay server over a WebSocket.
 */
class StreamService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.audiotest.STOP_STREAM"
        private const val CHANNEL_ID = "stream"
        private const val CHANNELS = 2

        private val logBuf = StringBuilder()
        private var logStart = 0L
        @Synchronized fun slogClear() { logBuf.setLength(0); logStart = System.currentTimeMillis() }
        @Synchronized fun slog(m: String) {
            val t = (System.currentTimeMillis() - logStart) / 1000.0
            logBuf.append(String.format("%.1fs ", t)).append(m).append('\n')
            if (logBuf.length > 40000) logBuf.delete(0, logBuf.length - 30000)
        }
        @Synchronized fun slogText(): String = logBuf.toString()

        @Volatile var status: String = "Idle"
        @Volatile var running: Boolean = false
    }

    @Volatile private var stopRequested = false
    @Volatile private var syncMs = 0
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_STOP) {
            stopRequested = true
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Streaming", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = android.app.PendingIntent.getService(
            this, 0,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sharing app audio")
            .setContentText("Tap Stop to end")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent.getIntExtra("code", 0)
        val data = intent.getParcelableExtra<Intent>("data")
        val pkg = intent.getStringExtra("pkg")
        val server = intent.getStringExtra("server") ?: ""
        val room = intent.getStringExtra("room") ?: ""
        val token = intent.getStringExtra("token") ?: ""
        val mode = intent.getStringExtra("mode") ?: "opus"
        syncMs = intent.getIntExtra("sync", 0)

        running = true
        stopRequested = false
        status = "Starting..."
        worker = Thread { runStream(code, data, pkg, server, room, token, mode) }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun runStream(code: Int, data: Intent?, pkg: String?, server: String, room: String, token: String, mode: String) {
        var mp: MediaProjection? = null
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        var ws: WebSocket? = null
        val client = OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        try {
            val uid = if (pkg != null) packageManager.getApplicationInfo(pkg, 0).uid else -1
            val mpm = getSystemService(MediaProjectionManager::class.java)
            mp = mpm.getMediaProjection(code, data!!)
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopRequested = true }
            }, Handler(Looper.getMainLooper()))

            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            if (uid >= 0) cfg.addMatchingUid(uid)

            // Modes: "opus" (20 ms frames), "aac" (AAC-LC), "pcm" (raw 16-bit, 10 ms frames).
            var opus = false
            var rate = 44100
            var frameSamples = 1024
            if (mode == "pcm") {
                rate = 48000
                frameSamples = 480
            } else if (mode == "opus" && Build.VERSION.SDK_INT >= 30) {
                try {
                    val of = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, CHANNELS).apply {
                        setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                    }
                    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                    c.configure(of, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    c.start()
                    codec = c
                    opus = true
                    rate = 48000
                    frameSamples = 960
                } catch (_: Throwable) {
                    try { codec?.release() } catch (_: Throwable) {}
                    codec = null
                }
            }
            val pcmMode = mode == "pcm"
            val frameBytes = frameSamples * CHANNELS * 2
            if (!pcmMode && codec == null) {
                val mf = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameBytes * 4)
                }
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                c.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
                codec = c
            }
            val enc = codec
            val codecName = if (pcmMode) "PCM" else if (opus) "Opus" else "AAC"

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, frameBytes * 2))
                .setAudioPlaybackCaptureConfig(cfg.build())
                .build()
            rec = recorder
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord not initialized")
            }

            // Connect to the relay.
            val base = server.trim().removeSuffix("/")
                .replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
            val wsUrl = (if (base.startsWith("ws")) base else "wss://$base") +
                "/ws/$room?role=host&token=$token"
            val connected = java.util.concurrent.atomic.AtomicBoolean(false)
            val wsError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val clockOffset = java.util.concurrent.atomic.AtomicLong(0) // serverTime - localTime
            val bestRtt = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
            val lastRtt = java.util.concurrent.atomic.AtomicLong(-1)
            val cur = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
            val needReconnect = java.util.concurrent.atomic.AtomicBoolean(false)
            val reconnectAt = java.util.concurrent.atomic.AtomicLong(0)
            val listenerImpl = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val codecStr = if (pcmMode) "pcm" else if (opus) "opus" else "mp4a.40.2"
                    webSocket.send(
                        """{"type":"config","codec":"$codecStr","rate":$rate,"channels":$CHANNELS,"frame":$frameSamples,"sync":$syncMs}"""
                    )
                    connected.set(true)
                    slog("websocket open (HTTP ${response.code}), config sent: $codecStr")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val j = org.json.JSONObject(text)
                        if (j.optString("type") == "pong") {
                            val now = System.currentTimeMillis()
                            val c = j.getLong("c")
                            val sv = j.getLong("s")
                            val rtt = now - c
                            var used = false
                            if (bestRtt.get() == Long.MAX_VALUE || rtt <= bestRtt.get() + 20) {
                                if (rtt < bestRtt.get()) bestRtt.set(rtt)
                                clockOffset.set(sv - (c + rtt / 2))
                                used = true
                            }
                            lastRtt.set(rtt)
                            slog("pong rtt=$rtt ms (best ${bestRtt.get()}) offset=${clockOffset.get()} ms used=$used")
                        }
                    } catch (_: Throwable) {}
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== cur.get()) return
                    connected.set(false)
                    val http = response?.code
                    slog("connection failed: ${t.javaClass.simpleName} ${t.message} http=$http")
                    if (http == 400 || http == 403) {
                        wsError.set("Server refused the connection (HTTP $http)")
                        stopRequested = true
                    } else {
                        needReconnect.set(true)
                        reconnectAt.set(System.currentTimeMillis() + 1500)
                    }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== cur.get()) return
                    connected.set(false)
                    slog("connection closed code=$code reason=$reason")
                    if (code == 4000) {
                        wsError.set("Another phone took over this room")
                        stopRequested = true
                    } else if (!stopRequested) {
                        needReconnect.set(true)
                        reconnectAt.set(System.currentTimeMillis() + 1500)
                    }
                }
            }
            fun connect() {
                connected.set(false)
                bestRtt.set(Long.MAX_VALUE)
                val sk = client.newWebSocket(Request.Builder().url(wsUrl).build(), listenerImpl)
                cur.set(sk)
                ws = sk
            }
            connect()

            slogClear()
            slog("start codec=$codecName rate=$rate frame=$frameSamples samples (${frameSamples * 1000 / rate} ms) " +
                "device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT} target=${pkg ?: "ALL"} " +
                "recBufFrames=${recorder.bufferSizeInFrames} server=$server")
            recorder.startRecording()
            val pcm = ByteArray(frameBytes)
            val info = MediaCodec.BufferInfo()
            var sent = 0L
            var dropped = 0L
            var lastPing = 0L
            var bytesOut = 0L
            status = "Connecting to server..."

            fun sendFrame(ts: Long, payload: ByteArray, off: Int, len: Int) {
                if (!connected.get()) return
                if (cur.get()!!.queueSize() > 512 * 1024) { dropped++; return }
                val out = ByteArray(8 + len)
                for (i in 0 until 8) out[i] = (ts shr (56 - 8 * i)).toByte()
                System.arraycopy(payload, off, out, 8, len)
                cur.get()!!.send(out.toByteString())
                sent++
                bytesOut += out.size
            }

            val audioTs = android.media.AudioTimestamp()
            var framesRead = 0L
            var wStart = System.currentTimeMillis()
            var nRead = 0
            var waitSum = 0L
            var waitMax = 0L
            var waitMin = Long.MAX_VALUE
            var encOut = 0
            var sentAtWin = 0L
            var bytesAtWin = 0L
            var droppedAtWin = 0L

            while (!stopRequested) {
                if (needReconnect.get() && System.currentTimeMillis() >= reconnectAt.get()) {
                    needReconnect.set(false)
                    slog("reconnecting...")
                    connect()
                }
                var got = 0
                val r0 = System.nanoTime()
                while (got < frameBytes && !stopRequested) {
                    val n = recorder.read(pcm, got, frameBytes - got)
                    if (n < 0) throw IllegalStateException("AudioRecord read error $n")
                    got += n
                }
                if (stopRequested) break
                val waitMs = (System.nanoTime() - r0) / 1_000_000
                framesRead += frameSamples
                nRead++
                waitSum += waitMs
                if (waitMs > waitMax) waitMax = waitMs
                if (waitMs < waitMin) waitMin = waitMs

                val nowLocal = System.currentTimeMillis()
                val ts = nowLocal + clockOffset.get()
                if (connected.get() && nowLocal - lastPing > 2000) {
                    lastPing = nowLocal
                    cur.get()!!.send("""{"type":"ping","c":$nowLocal}""")
                }

                if (enc == null) {
                    sendFrame(ts, pcm, 0, got)
                    encOut++
                } else {
                    val inIdx = enc.dequeueInputBuffer(20_000)
                    if (inIdx >= 0) {
                        val ib = enc.getInputBuffer(inIdx)!!
                        ib.clear()
                        ib.put(pcm, 0, got)
                        enc.queueInputBuffer(inIdx, 0, got, System.nanoTime() / 1000, 0)
                    }
                    while (true) {
                        val outIdx = enc.dequeueOutputBuffer(info, 0)
                        if (outIdx < 0) break
                        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val ob = enc.getOutputBuffer(outIdx)!!
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val hdr = if (opus) 0 else 7
                            val frame = ByteArray(info.size + hdr)
                            if (!opus) addAdtsHeader(frame, info.size + 7)
                            ob.get(frame, hdr, info.size)
                            sendFrame(ts, frame, 0, frame.size)
                            encOut++
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    }
                }

                if (nowLocal - wStart >= 1000) {
                    // How far behind real time are we reading the capture buffer?
                    var backlog = "n/a"
                    if (recorder.getTimestamp(audioTs, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                        val est = audioTs.framePosition + (System.nanoTime() - audioTs.nanoTime) * rate / 1_000_000_000L
                        backlog = "${(est - framesRead) * 1000 / rate} ms"
                    }
                    slog("read n=$nRead wait avg=${waitSum / maxOf(nRead, 1)} min=$waitMin max=$waitMax ms | " +
                        "capture backlog=$backlog | enc out=$encOut | sent=${sent - sentAtWin} " +
                        "(${(bytesOut - bytesAtWin) * 8 / 1000} kbit) dropped=${dropped - droppedAtWin} " +
                        "sockQueue=${cur.get()!!.queueSize()} B | rtt last=${lastRtt.get()} best=" +
                        (if (bestRtt.get() == Long.MAX_VALUE) "?" else "${bestRtt.get()}") +
                        " offset=${clockOffset.get()} ms")
                    wStart = nowLocal; nRead = 0; waitSum = 0; waitMax = 0; waitMin = Long.MAX_VALUE
                    encOut = 0; sentAtWin = sent; bytesAtWin = bytesOut; droppedAtWin = dropped
                }

                status = if (!connected.get()) (if (needReconnect.get()) "Reconnecting to server..." else "Connecting to server...")
                else "Streaming $codecName (frames sent: $sent, dropped: $dropped, server RTT: " +
                    (if (bestRtt.get() == Long.MAX_VALUE) "?" else "${bestRtt.get()} ms") + ")"
            }
            slog("stopped: ${wsError.get() ?: "by user"}")
            status = wsError.get() ?: "Stopped"
        } catch (t: Throwable) {
            status = "ERROR: " + t.javaClass.simpleName + ": " + (t.message ?: "")
            slog(status)
        } finally {
            try { ws?.close(1000, "bye") } catch (_: Throwable) {}
            try { rec?.stop() } catch (_: Throwable) {}
            try { rec?.release() } catch (_: Throwable) {}
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { mp?.stop() } catch (_: Throwable) {}
            client.dispatcher.executorService.shutdown()
            running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** AAC-LC, 44.1 kHz, stereo ADTS header. */
    private fun addAdtsHeader(out: ByteArray, len: Int) {
        val profile = 2        // AAC LC
        val freqIdx = 4        // 44100 Hz
        val chan = 2
        out[0] = 0xFF.toByte()
        out[1] = 0xF1.toByte()
        out[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (chan shr 2)).toByte()
        out[3] = (((chan and 3) shl 6) + (len shr 11)).toByte()
        out[4] = ((len and 0x7FF) shr 3).toByte()
        out[5] = (((len and 7) shl 5) + 0x1F).toByte()
        out[6] = 0xFC.toByte()
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }
}
