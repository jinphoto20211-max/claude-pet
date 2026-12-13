package com.rodywake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class WakeService : Service() {
    companion object {
        const val CHANNEL_ID = "rody_wake_channel"
        const val ACTION_STATUS = "com.rodywake.STATUS"
        var isRunning = false
            private set
    }

    private var workerThread: Thread? = null
    @Volatile private var keepRunning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val modelFile = intent?.getStringExtra("modelFile") ?: "rody_ya_v0.1.onnx"
        val threshold = intent?.getFloatExtra("threshold", 0.75f) ?: 0.75f
        val targetPkg = intent?.getStringExtra("targetPkg") ?: "com.facebook.aura"

        createChannel()
        startForeground(1, buildNotification("대기 중... ($modelFile)"))

        if (!isRunning) {
            isRunning = true
            keepRunning = true
            workerThread = Thread {
                runLoop(modelFile, threshold, targetPkg)
            }.apply { start() }
        }
        return START_STICKY
    }

    private fun runLoop(modelFile: String, threshold: Float, targetPkg: String) {
        var detector: WakeWordDetector? = null
        var recorder: AudioRecord? = null
        try {
            detector = WakeWordDetector(applicationContext, modelFile, threshold)
            val minBuf = AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 1280 * 4)
            )
            recorder.startRecording()
            sendStatus("듣는 중... ($modelFile)")

            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            val buf = ShortArray(1280)
            while (keepRunning) {
                val read = recorder.read(buf, 0, buf.size)
                if (read == buf.size) {
                    val mode = am.mode
                    if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL) {
                        continue
                    }
                    val res = detector.processChunk(buf)
                    if (res != null && res > 0f) {
                        sendStatus("✨ 호출됨! (${(res * 100).toInt()}%) -> Muse 실행")
                        try {
                            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75).startTone(ToneGenerator.TONE_PROP_BEEP, 160)
                        } catch (_: Exception) {}

                        recorder.stop()
                        RodyAccessibilityService.triggerAutoCallAndMaximize()
                        launchTarget(targetPkg)
                        Thread.sleep(15000)
                        if (keepRunning) {
                            detector.reset()
                            recorder.startRecording()
                            sendStatus("다시 듣는 중...")
                        }
                    } else if (res != null && res < 0f) {
                        sendStatus("소리 감지 (${((-res) * 100).toInt()}%)")
                    }
                }
            }
        } catch (e: Exception) {
            sendStatus("오류: ${e.message}")
        } finally {
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { detector?.close() } catch (_: Exception) {}
            isRunning = false
            sendStatus("중지됨")
        }
    }

    private fun launchTarget(pkg: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(launchIntent)
        } else {
            sendStatus("앱을 찾을 수 없음: $pkg")
        }
    }

    private fun sendStatus(msg: String) {
        sendBroadcast(Intent(ACTION_STATUS).putExtra("msg", msg).setPackage(packageName))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Rody Wake", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, WakeService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Rody Wake 실행 중")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "중지", stopIntent)
            .build()
    }

    override fun onDestroy() {
        keepRunning = false
        isRunning = false
        super.onDestroy()
    }
}
