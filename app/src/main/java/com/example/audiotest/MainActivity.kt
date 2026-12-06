package com.example.audiotest

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

class MainActivity : Activity() {

    private class AppItem(val label: String, val pkg: String?)

    private val apps = ArrayList<AppItem>()
    private lateinit var spinner: Spinner
    private lateinit var status: TextView
    private lateinit var recordBtn: Button
    private lateinit var playBtn: Button
    private var player: MediaPlayer? = null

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
            text = "1) Start playing music in the app you want to test.\n" +
                "2) Pick that app below, tap Record, allow the screen-capture dialog.\n" +
                "3) Wait 10 seconds. The result tells you if its audio can be captured."
        }, lp())

        loadApps()
        spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, apps.map { it.label }
        )
        root.addView(spinner, lp())

        recordBtn = Button(this).apply {
            text = "Record 10 s"
            setOnClickListener { onRecordClicked() }
        }
        root.addView(recordBtn, lp())

        playBtn = Button(this).apply {
            text = "Play last recording"
            isEnabled = false
            setOnClickListener { playLast() }
        }
        root.addView(playBtn, lp())

        status = TextView(this).apply { text = "Ready." }
        root.addView(status, lp())

        setContentView(root)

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

    private fun onRecordClicked() {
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
            status.text = "Allow the permissions, then tap Record again."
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
            val pkg = apps[spinner.selectedItemPosition].pkg
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("pkg", pkg)
            startForegroundService(i)
            status.text = "Recording for 10 seconds... (keep the music playing)"
        } else {
            status.text = "Screen-capture permission was denied."
        }
    }

    private fun refresh() {
        val p = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE)
        if (!p.contains("ts")) return
        val error = p.getString("error", null)
        val path = p.getString("path", null)
        val peak = p.getInt("peak", 0)
        playBtn.isEnabled = path != null
        status.text = when {
            error != null -> "Error: $error"
            peak < 100 -> "Done. Peak level ${peak * 100 / 32767}% = SILENT.\n" +
                "Either nothing was playing, or this app blocks audio capture."
            else -> "Done. Peak level ${peak * 100 / 32767}% = audio WAS captured.\n" +
                "Tap Play to hear what was recorded."
        }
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
