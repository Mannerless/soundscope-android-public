package com.mannerless.soundscope.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.mannerless.soundscope.MainActivity
import com.mannerless.soundscope.audio.AudioCapture
import com.mannerless.soundscope.audio.CaptureSourceSelector
import com.mannerless.soundscope.audio.dbfs
import com.mannerless.soundscope.dsp.Config
import com.mannerless.soundscope.dsp.Dsp
import com.mannerless.soundscope.dsp.EventLog
import com.mannerless.soundscope.dsp.Events
import com.mannerless.soundscope.dsp.Identify
import com.mannerless.soundscope.dsp.NoiseFloor
import com.mannerless.soundscope.dsp.Pipeline
import com.mannerless.soundscope.dsp.Report
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.max

/**
 * Continuous ambient-sound monitoring, ported from soundscope's `watch`
 * command: capture -> analyse a rolling window -> log every event -> notify
 * on confident identifications. Runs as a foreground service with type
 * "microphone" (Android 14+ requires this be started from a visible
 * Activity, not from the background - MainActivity is the only starter).
 */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var identify: Identify? = null

    companion object {
        const val ACTION_STOP = "com.mannerless.soundscope.watch.STOP"
        private const val FOREGROUND_CHANNEL = "watch_foreground"
        private const val EVENT_CHANNEL = "watch_events"
        private const val FOREGROUND_NOTIF_ID = 1
        private const val WINDOW_SEC = 20.0
        private const val SENSITIVITY = "normal"
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(
            FOREGROUND_NOTIF_ID,
            buildForegroundNotification("Warming up..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        if (job == null) {
            job = scope.launch { runWatchLoop() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        job = null
        WatchState.reset()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun runWatchLoop() {
        WatchState.reset()
        WatchState.isRunning.value = true
        try {
            val id = Identify(applicationContext)
            identify = id

            // Calibration (NoiseFloor.bias, Events.calibGamma) runs a ~16-25s
            // synthetic STFT on first use - pay that cost here, off the first
            // real analysis window, not silently inside it.
            withContext(Dispatchers.Default) {
                val warm = DoubleArray(Config.ANALYSIS_SR) // 1s of silence is enough to trigger both caches
                val mag = Dsp.stft(warm, Config.N_FFT, Config.HOP).magnitude()
                NoiseFloor.noisePower(mag)
                Events.detectionField(mag, Config.ANALYSIS_SR, Config.HOP, Config.N_FFT)
            }
            updateForegroundNotification("Listening...")

            val info = CaptureSourceSelector.choose(applicationContext)
            val capture = AudioCapture(info)
            val record = capture.start()
            val windowSamples = (WINDOW_SEC * info.sampleRate).toInt()
            val meterBuf = ShortArray(max(1, info.sampleRate / 10))
            val windowBuf = ArrayList<Double>(windowSamples)

            try {
                while (coroutineContext.isActive) {
                    val n = record.read(meterBuf, 0, meterBuf.size)
                    if (n <= 0) continue
                    WatchState.latestLevelDbfs.value = dbfs(meterBuf, n)
                    for (i in 0 until n) windowBuf.add(meterBuf[i] / 32768.0)
                    if (windowBuf.size >= windowSamples) {
                        val window = DoubleArray(windowBuf.size) { windowBuf[it] }
                        windowBuf.clear()
                        val res = Pipeline.analyse(
                            window, info.sampleRate, source = "watch",
                            sensitivity = SENSITIVITY, identifyEvents = true,
                            enhanceAudio = true, identifier = id,
                        )
                        handleResult(res)
                    }
                }
            } finally {
                capture.stop()
            }
        } catch (e: Exception) {
            WatchState.errorMessage.value = e.message ?: e.toString()
        } finally {
            WatchState.isRunning.value = false
        }
    }

    private fun handleResult(res: com.mannerless.soundscope.dsp.Result) {
        if (res.events.isEmpty()) return
        val logFile = File(filesDir, "events.jsonl")
        EventLog.append(logFile, res.source, res.events)

        val watchEvents = res.events.map { ev ->
            @Suppress("UNCHECKED_CAST")
            val tags = ev.metrics["tags"] as? List<Map<String, Any>>
            val best = Report.bestLabel(tags)
            WatchEvent(
                timestampMs = System.currentTimeMillis(),
                label = best?.get("label") as? String,
                confidence = best?.get("score") as? Double,
                distanceVerdict = ev.metrics["distance_verdict"] as? String,
                distanceScore = ev.metrics["distance_score"] as? Double,
                start = ev.start, end = ev.end, bandHz = ev.band,
            )
        }
        WatchState.pushEvents(watchEvents)

        for (we in watchEvents) {
            if (we.label != null) postEventNotification(we)
        }
    }

    private fun postEventNotification(we: WatchEvent) {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val text = buildString {
            append(we.distanceVerdict ?: "")
            if (we.confidence != null) {
                append("  (")
                append("%.0f".format(we.confidence * 100))
                append("%)")
            }
        }
        val notification = NotificationCompat.Builder(this, EVENT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(we.label)
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(this).notify(we.timestampMs.toInt(), notification)
    }

    private fun createChannels() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(FOREGROUND_CHANNEL, "Listening status", NotificationManager.IMPORTANCE_LOW),
        )
        mgr.createNotificationChannel(
            NotificationChannel(EVENT_CHANNEL, "Detected sounds", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun buildForegroundNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, WatchService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, FOREGROUND_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Soundscope")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateForegroundNotification(status: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(FOREGROUND_NOTIF_ID, buildForegroundNotification(status))
    }
}
