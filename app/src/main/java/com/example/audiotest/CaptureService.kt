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
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Records 10 seconds of other apps' playback audio (AudioPlaybackCapture),
 * optionally restricted to a single app, and saves it as a WAV file.
 * Saves a diagnostics string so failures can be understood.
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_DONE = "com.example.audiotest.DONE"
        const val PREFS = "last"
        private const val CHANNEL_ID = "capture"
        private const val RATE = 44100
        private const val SECONDS = 10
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Capture", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Capturing app audio")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        // Must be a foreground service of type mediaProjection BEFORE getMediaProjection().
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent.getIntExtra("code", 0)
        val data = intent.getParcelableExtra<Intent>("data")
        val pkg = intent.getStringExtra("pkg")

        Thread {
            var peak = 0
            var path: String? = null
            var error: String? = null
            val diag = StringBuilder()
            diag.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" target=").append(pkg ?: "ALL")
            try {
                val uid = if (pkg != null) packageManager.getApplicationInfo(pkg, 0).uid else -1
                diag.append(" uid=").append(uid)
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val mp: MediaProjection = mpm.getMediaProjection(code, data!!)
                mp.registerCallback(object : MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
                diag.append(" projection=ok")

                val cfgBuilder = AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                if (uid >= 0) cfgBuilder.addMatchingUid(uid)

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val minBuf = AudioRecord.getMinBufferSize(
                    RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
                )
                diag.append(" minBuf=").append(minBuf)
                val rec = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuf * 4)
                    .setAudioPlaybackCaptureConfig(cfgBuilder.build())
                    .build()
                diag.append(" recState=").append(rec.state)
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord not initialized (state=${rec.state})")
                }

                val out = ByteArrayOutputStream()
                val buf = ByteArray(minBuf)
                rec.startRecording()
                diag.append(" recording=").append(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                var reads = 0
                var errors = 0
                var lastCode = 0
                val end = SystemClock.elapsedRealtime() + SECONDS * 1000L
                while (SystemClock.elapsedRealtime() < end) {
                    val n = rec.read(buf, 0, buf.size)
                    reads++
                    lastCode = n
                    if (n < 0) {
                        errors++
                        SystemClock.sleep(50)
                    } else if (n > 0) {
                        out.write(buf, 0, n)
                        var j = 0
                        while (j + 1 < n) {
                            val s = ((buf[j + 1].toInt() shl 8) or (buf[j].toInt() and 0xff)).toShort().toInt()
                            val a = abs(s)
                            if (a > peak) peak = a
                            j += 2
                        }
                    }
                }
                rec.stop()
                rec.release()
                mp.stop()
                diag.append(" reads=").append(reads)
                    .append(" readErrors=").append(errors)
                    .append(" lastRead=").append(lastCode)
                    .append(" bytes=").append(out.size())

                val file = File(getExternalFilesDir(null), "capture.wav")
                writeWav(file, out.toByteArray(), RATE, 2)
                path = file.absolutePath
            } catch (t: Throwable) {
                error = t.javaClass.simpleName + ": " + (t.message ?: "")
            }

            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt("peak", peak)
                .putString("path", path)
                .putString("error", error)
                .putString("diag", diag.toString())
                .putLong("ts", System.currentTimeMillis())
                .apply()
            sendBroadcast(Intent(ACTION_DONE).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()

        return START_NOT_STICKY
    }

    private fun writeWav(file: File, pcm: ByteArray, rate: Int, channels: Int) {
        val bits = 16
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray())
        h.putInt(36 + pcm.size)
        h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray())
        h.putInt(16)
        h.putShort(1)
        h.putShort(channels.toShort())
        h.putInt(rate)
        h.putInt(rate * channels * bits / 8)
        h.putShort((channels * bits / 8).toShort())
        h.putShort(bits.toShort())
        h.put("data".toByteArray())
        h.putInt(pcm.size)
        file.outputStream().use {
            it.write(h.array())
            it.write(pcm)
        }
    }
}
