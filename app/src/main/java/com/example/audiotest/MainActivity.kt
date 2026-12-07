package com.example.audiotest

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import java.security.SecureRandom
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.sin

class MainActivity : Activity() {

    private class AppItem(val label: String, val pkg: String?)

    private val apps = ArrayList<AppItem>()
    private lateinit var spinner: Spinner
    private lateinit var status: TextView
    private lateinit var playBtn: Button
    private var player: MediaPlayer? = null

    private var mode = 0 // 0 = test recording, 1 = self-test, 2 = stream
    private lateinit var serverEdit: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var syncSpinner: Spinner
    private val syncOptions = listOf(0 to "Sync: off (lowest delay, listeners may differ)", 1000 to "Sync: shared delay 1.0 s", 1500 to "Sync: shared delay 1.5 s", 2000 to "Sync: shared delay 2.0 s", 3000 to "Sync: shared delay 3.0 s")
    private val modes = listOf("opus" to "Opus (WebSocket) - low latency", "aac" to "AAC (WebSocket)", "pcm" to "PCM raw (WebSocket) - no codec, high bandwidth")
    private lateinit var streamStatus: TextView
    private lateinit var linkText: TextView
    private lateinit var logView: TextView
    private lateinit var qrView: WebView
    private val ui = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            streamStatus.text = "Stream: " + StreamService.status
            val lines = StreamService.slogText().trimEnd().split('\n')
            logView.text = lines.takeLast(25).joinToString("\n")
            ui.postDelayed(this, 1000)
        }
    }

    private val reqPerm = 1
    private val reqCapture = 2

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun lp() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = pad / 2 }

        root.addView(TextView(this).apply {
            text = "STREAM: share one app's audio with someone via a QR code."
        }, lp())
        serverEdit = EditText(this).apply {
            hint = "Server, e.g. syncy.yourname.workers.dev"
            setSingleLine()
            setText(getSharedPreferences("cfg", MODE_PRIVATE).getString("server", "") ?.ifBlank { null } ?: "https://syncy.themonst.workers.dev/")
        }
        root.addView(serverEdit, lp())

        loadApps()
        spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, apps.map { it.label }
        )
        root.addView(spinner, lp())

        modeSpinner = Spinner(this)
        modeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, modes.map { it.second }
        )
        root.addView(modeSpinner, lp())
        syncSpinner = Spinner(this)
        syncSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, syncOptions.map { it.second }
        )
        root.addView(syncSpinner, lp())
        root.addView(Button(this).apply {
            text = "Start streaming"
            setOnClickListener { onRecordClicked(2) }
        }, lp())
        root.addView(Button(this).apply {
            text = "Stop streaming"
            setOnClickListener {
                startService(Intent(this@MainActivity, StreamService::class.java)
                    .setAction(StreamService.ACTION_STOP))
            }
        }, lp())
        streamStatus = TextView(this).apply { text = "Stream: Idle" }
        root.addView(streamStatus, lp())
        qrView = WebView(this).apply {
            settings.javaScriptEnabled = true
            setBackgroundColor(0xFFFFFFFF.toInt())
            visibility = android.view.View.GONE
        }
        root.addView(qrView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (340 * resources.displayMetrics.density).toInt()
        ).apply { topMargin = pad / 2 })
        linkText = TextView(this).apply { setTextIsSelectable(true) }
        root.addView(linkText, lp())

        root.addView(Button(this).apply {
            text = "Copy stream log"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("syncy log", StreamService.slogText()))
                streamStatus.text = "Stream log copied (" + StreamService.slogText().length + " chars)."
            }
        }, lp())
        logView = TextView(this).apply {
            textSize = 9f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(logView, lp())

        root.addView(TextView(this).apply {
            text = "\n--- Capture test ---\nA) SELF-TEST: the app plays a beep and records itself.\n" +
                "B) Start music in another app, pick it above and tap Record."
        }, lp())

        root.addView(Button(this).apply {
            text = "A) Self-test (beep)"
            setOnClickListener { onRecordClicked(1) }
        }, lp())

        root.addView(Button(this).apply {
            text = "B) Record 10 s from selected app"
            setOnClickListener { onRecordClicked(0) }
        }, lp())

        playBtn = Button(this).apply {
            text = "Play last recording"
            isEnabled = false
            setOnClickListener { playLast() }
        }
        root.addView(playBtn, lp())

        status = TextView(this).apply {
            text = "Ready."
            setTextIsSelectable(true)
        }
        root.addView(status, lp())

        setContentView(ScrollView(this).apply { addView(root) })

        val filter = IntentFilter(CaptureService.ACTION_DONE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        refresh()
        ui.post(poll)
    }

    override fun onDestroy() {
        ui.removeCallbacks(poll)
        unregisterReceiver(receiver)
        player?.release()
        super.onDestroy()
    }

    private fun loadApps() {
        apps.add(AppItem("All media apps (any app)", null))
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(launch, 0)
            .map { AppItem(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != packageName }
            .sortedBy { it.label.lowercase() }
        apps.addAll(found)
    }

    private fun onRecordClicked(m: Int) {
        mode = m
        if (m == 2) {
            val sv = serverEdit.text.toString().trim()
            if (sv.isEmpty()) {
                streamStatus.text = "Stream: enter the server address first."
                return
            }
            getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("server", sv).apply()
        }
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), reqPerm)
            status.text = "Allow the permissions, then tap the button again."
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode == RESULT_OK && data != null) {
            if (mode == 2) {
                startStream(resultCode, data)
                return
            }
            val self = mode == 1
            val pkg = if (self) packageName else apps[spinner.selectedItemPosition].pkg
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("pkg", pkg)
            startForegroundService(i)
            if (self) {
                status.text = "Self-test: recording and playing a beep for 10 seconds..."
                playTone(10)
            } else {
                status.text = "Recording for 10 seconds... (keep the music playing)"
            }
        } else {
            val msg = "Screen-capture permission was denied (resultCode=$resultCode)."
            if (mode == 2) streamStatus.text = "Stream: $msg" else status.text = msg
        }
    }

    private fun randomId(len: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val r = SecureRandom()
        return String(CharArray(len) { chars[r.nextInt(chars.length)] })
    }

    private fun startStream(code: Int, data: Intent) {
        val server = serverEdit.text.toString().trim().removeSuffix("/")
            .removePrefix("https://").removePrefix("http://")
        val cfgPrefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val room = cfgPrefs.getString("room", null) ?: randomId(10).also { cfgPrefs.edit().putString("room", it).apply() }
        val token = cfgPrefs.getString("token", null) ?: randomId(24).also { cfgPrefs.edit().putString("token", it).apply() }
        val pkg = apps[spinner.selectedItemPosition].pkg
        startForegroundService(
            Intent(this, StreamService::class.java)
                .putExtra("code", code)
                .putExtra("data", data)
                .putExtra("pkg", pkg)
                .putExtra("server", server)
                .putExtra("room", room)
                .putExtra("token", token)
                .putExtra("mode", modes[modeSpinner.selectedItemPosition].first)
                .putExtra("sync", syncOptions[syncSpinner.selectedItemPosition].first)
        )
        qrView.visibility = android.view.View.VISIBLE
        qrView.loadUrl("https://$server/qr/$room")
        linkText.text = "Listener link: https://$server/l/$room"
    }

    private fun playTone(seconds: Int) {
        Thread {
            try {
                Thread.sleep(1000) // let the capture start first
                val rate = 44100
                val minBuf = AudioTrack.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                )
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                val frames = rate / 10
                val buf = ShortArray(frames * 2)
                var phase = 0.0
                repeat((seconds + 1) * 10) {
                    for (k in 0 until frames) {
                        val v = (sin(phase) * 12000).toInt().toShort()
                        buf[2 * k] = v
                        buf[2 * k + 1] = v
                        phase += 2 * PI * 440 / rate
                    }
                    track.write(buf, 0, buf.size)
                }
                track.stop()
                track.release()
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun refresh() {
        val p = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE)
        if (!p.contains("ts")) return
        val error = p.getString("error", null)
        val path = p.getString("path", null)
        val peak = p.getInt("peak", 0)
        val diag = p.getString("diag", "") ?: ""
        playBtn.isEnabled = path != null
        val headline = when {
            error != null -> "ERROR: $error"
            peak < 100 -> "Done. Peak level ${peak * 100 / 32767}% = SILENT.\n" +
                "Nothing was captured (nothing playing, or capture is blocked)."
            else -> "Done. Peak level ${peak * 100 / 32767}% = audio WAS captured.\n" +
                "Tap Play to hear what was recorded."
        }
        status.text = headline + "\n\nDiagnostics (send me this text):\n" + diag
    }

    private fun playLast() {
        val path = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE).getString("path", null)
            ?: return
        try {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                start()
            }
        } catch (t: Throwable) {
            status.text = "Playback error: ${t.message}"
        }
    }
}
