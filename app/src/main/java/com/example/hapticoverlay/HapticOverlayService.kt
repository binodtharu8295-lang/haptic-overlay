package com.example.hapticoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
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
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import androidx.core.app.NotificationCompat
import kotlin.math.abs

class HapticOverlayService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        const val EXTRA_SENSITIVITY = "EXTRA_SENSITIVITY"
        const val EXTRA_BEAT_GAP_MS = "EXTRA_BEAT_GAP_MS"
        private const val CHANNEL_ID = "haptic_overlay_channel"
        private const val NOTIF_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var isCapturing = false
    private var hapticsEnabled = true
    private var sensitivity = 0.45f
    private var beatGapMs = 240L
    private var lastPulseAt = 0L
    private var rollingPeak = 0.15f
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 0.45f)
            beatGapMs = intent.getLongExtra(EXTRA_BEAT_GAP_MS, 240L)
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
            val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            startAsForeground()
            showBubble()
            if (resultCode != -1 && resultData != null) {
                startAudioCapture(resultCode, resultData)
            }
        }
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Haptic Overlay Sync",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("HapticOverlay Active")
            .setContentText("Syncing haptics in the background")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun showBubble() {
        if (bubbleView != null) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 320
        }

        val toggleBtn = view.findViewById<ImageButton>(R.id.btnToggleHaptics)
        val closeBtn = view.findViewById<ImageButton>(R.id.btnCloseOverlay)

        toggleBtn.setOnClickListener {
            hapticsEnabled = !hapticsEnabled
            toggleBtn.setImageResource(
                if (hapticsEnabled) android.R.drawable.ic_media_play
                else android.R.drawable.ic_media_pause
            )
        }

        closeBtn.setOnClickListener {
            stopSelf()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - touchX).toInt()
                    params.y = startY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
        bubbleView = view
    }

    private fun startAudioCapture(resultCode: Int, resultData: Intent) {
        stopAudioCapture()
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData) ?: return
        mediaProjection = projection

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()

        val sampleRate = 22050
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf.coerceAtLeast(4096))
            .setAudioPlaybackCaptureConfig(config)
            .build()

        audioRecord = recorder
        isCapturing = true

        Thread {
            try {
                recorder.startRecording()
                val buffer = ShortArray(1024)
                while (isCapturing) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0 && hapticsEnabled) {
                        var sum = 0.0
                        for (i in 0 until read) {
                            sum += abs(buffer[i].toInt()) / 32768.0
                        }
                        val rms = (sum / read).toFloat()
                        rollingPeak = (rollingPeak * 0.96f).coerceAtLeast(rms)
                        val normalized = (rms / rollingPeak.coerceAtLeast(0.02f)).coerceIn(0f, 1f)

                        val now = System.currentTimeMillis()
                        if (normalized >= sensitivity && (now - lastPulseAt) >= beatGapMs) {
                            lastPulseAt = now
                            val amp = ((normalized * 255).toInt()).coerceIn(40, 220)
                            mainHandler.post { triggerPulse(26L, amp) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun triggerPulse(durationMs: Long, amplitude: Int) {
        if (!hapticsEnabled) return
        val effect = VibrationEffect.createOneShot(durationMs, amplitude)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            val vib = getSystemService(VIBRATOR_SERVICE) as Vibrator
            vib.vibrate(effect)
        }
    }

    private fun stopAudioCapture() {
        isCapturing = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onDestroy() {
        stopAudioCapture()
        bubbleView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        bubbleView = null
        super.onDestroy()
    }
}
