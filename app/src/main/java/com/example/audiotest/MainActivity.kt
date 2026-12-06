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
import android.view.ViewGroup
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

    private var selfTest = false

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
            text = "A) SELF-TEST first: tap it. The app plays a beep and records itself. " +
                "If this fails, the problem is the app/phone, not Spotify.\n\n" +
                "B) Then start music in another app, pick it below and tap Record."
        }, lp())

        root.addView(Button(this).apply {
            text = "A) Self-test (beep)"
            setOnClickListener { onRecordClicked(true) }
        }, lp())

        loadApps()
        spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, apps.map { it.label }
        )
        root.addView(spinner, lp())

        root.addView(Button(this).apply {
            text = "B) Record 10 s from selected app"
            setOnClickListener { onRecordClicked(false) }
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
    }

    override fun onDestroy() {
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

    private fun onRecordClicked(self: Boolean) {
        selfTest = self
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
            val pkg = if (selfTest) packageName else apps[spinner.selectedItemPosition].pkg
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("pkg", pkg)
            startForegroundService(i)
            if (selfTest) {
                status.text = "Self-test: recording and playing a beep for 10 seconds..."
                playTone(10)
            } else {
                status.text = "Recording for 10 seconds... (keep the music playing)"
            }
        } else {
            status.text = "Screen-capture permission was denied (resultCode=$resultCode)."
        }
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
