package com.jarvis.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class JarvisService : Service() {

    companion object {
        const val ACTION_TRIGGER = "com.jarvis.assistant.TRIGGER"
        const val ACTION_STOP = "com.jarvis.assistant.STOP"
        private const val CHANNEL = "jarvis_listening"
        private const val NOTIFICATION_ID = 1
        private const val SAMPLE_RATE = 16_000
        private const val IDLE_UNLOAD_MS = 15 * 60_000L
        private const val TAG = "JarvisService"

        @Volatile
        var running = false
            private set
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var manualTrigger = false

    private lateinit var speaker: Speaker
    private lateinit var overlay: Overlay
    private lateinit var brain: Brain
    private lateinit var session: VoiceSession

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TRIGGER) manualTrigger = true
        if (!running) startListening()
        return START_STICKY
    }

    private fun goForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Jarvis listening", NotificationManager.IMPORTANCE_LOW)
        )
        fun action(act: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, JarvisService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_jarvis)
            .setContentTitle("Jarvis is listening")
            .setContentText("Say “Hey Jarvis”")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Talk", action(ACTION_TRIGGER, 1))
            .addAction(0, "Stop", action(ACTION_STOP, 2))
            .build()
        return try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            true
        } catch (e: Exception) {
            // Microphone foreground services can only be started while the app is visible and permitted.
            Log.e(TAG, "Cannot start foreground service: open the Jarvis app and tap Start", e)
            false
        }
    }

    private fun startListening() {
        running = true
        speaker = Speaker(this)
        overlay = Overlay(this)
        brain = Brain(this, Actions(this), LocalBrain(this))
        session = VoiceSession(this, speaker, overlay, brain)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:listening").apply { acquire() }
        loop = scope.launch { wakeLoop() }
        scope.launch {
            while (isActive) {
                delay(60_000)
                brain.unloadIfIdle(IDLE_UNLOAD_MS)
            }
        }
    }

    private suspend fun wakeLoop() {
        val detector = WakeWordDetector(this)
        try {
            while (scope.isActive) {
                val recorder = createRecorder()
                if (recorder == null) {
                    delay(3_000)
                    continue
                }
                var triggered = false
                try {
                    recorder.startRecording()
                    val buf = ShortArray(WakeWordDetector.CHUNK)
                    val scaled = ShortArray(WakeWordDetector.CHUNK)
                    while (scope.isActive && !triggered) {
                        if (!readChunk(recorder, buf)) break
                        if (manualTrigger) {
                            manualTrigger = false
                            triggered = true
                        } else {
                            val t0 = System.nanoTime()
                            val score = detector.process(autoGain(buf, scaled))
                            Diag.update(buf, score, (System.nanoTime() - t0) / 1e6f)
                            if (score > 0.3f) Log.d(TAG, "wake score $score")
                            triggered = score >= Prefs.threshold(this)
                        }
                    }
                } finally {
                    runCatching { recorder.stop() }
                    recorder.release()
                }
                if (triggered) {
                    scope.launch { brain.warmUp() }
                    try {
                        withContext(Dispatchers.Main) { session.run() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Session failed", e)
                    }
                    detector.reset()
                } else {
                    delay(1_000)
                }
            }
        } finally {
            detector.close()
        }
    }

    private var peakRms = 0f

    /** Boosts quiet microphones (up to 6x) so soft or distant speech reaches the model at a normal level. */
    private fun autoGain(src: ShortArray, dst: ShortArray): ShortArray {
        var sum = 0.0
        for (s in src) sum += s.toDouble() * s
        val rms = Math.sqrt(sum / src.size).toFloat()
        peakRms = maxOf(rms, peakRms * 0.995f)
        val gain = (2500f / maxOf(peakRms, 300f)).coerceIn(1f, 6f)
        for (i in src.indices) dst[i] = (src[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        return dst
    }

    private fun createRecorder(): AudioRecord? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, WakeWordDetector.CHUNK * 4)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        return rec
    }

    private fun readChunk(rec: AudioRecord, buf: ShortArray): Boolean {
        var n = 0
        while (n < buf.size) {
            val r = rec.read(buf, n, buf.size - n)
            if (r < 0) return false
            n += r
        }
        return true
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        if (::speaker.isInitialized) speaker.shutdown()
        if (::brain.isInitialized) brain.shutdown()
        if (::overlay.isInitialized) overlay.hide()
        super.onDestroy()
    }
}
