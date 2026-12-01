package com.example.alarm

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.audio.VoiceManager
import com.example.data.AlarmEventLogger
import com.example.data.AppDatabase
import com.example.data.PreferencesManager
import com.example.widget.MedicationWidgetProvider
import java.util.Calendar

class AlarmPlaybackService : Service() {

    companion object {
        const val ACTION_START_ALARM = "com.example.action.START_ALARM"
        const val ACTION_STOP_ALARM = "com.example.action.STOP_ALARM"
        const val ACTION_ALARM_DISMISSED = "com.example.action.ALARM_DISMISSED"
        const val EXTRA_ONLY_IF_IDLE = "extra_only_if_idle"

        @Volatile
        var isServiceActive: Boolean = false
            private set

        @Volatile
        var activeMedicationId: Long = -1L
            private set

        @Volatile
        var activeScheduledTime: String = ""
            private set

        fun startAlarm(
            context: Context,
            medicationId: Long,
            medicationName: String,
            dosage: String,
            mealTiming: String,
            scheduledTime: String,
            colorHex: Long,
            audioPath: String?,
            isSnooze: Boolean,
            isTest: Boolean,
            onlyIfIdle: Boolean = false
        ) {
            val intent = Intent(context, AlarmPlaybackService::class.java).apply {
                action = ACTION_START_ALARM
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_DOSAGE, dosage)
                putExtra(AlarmScheduler.EXTRA_MEAL_TIMING, mealTiming)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_COLOR_HEX, colorHex)
                putExtra(AlarmScheduler.EXTRA_AUDIO_PATH, audioPath)
                putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, isSnooze)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
                putExtra(EXTRA_ONLY_IF_IDLE, onlyIfIdle)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopAlarm(context: Context) {
            try {
                val intent = Intent(context, AlarmPlaybackService::class.java).apply {
                    action = ACTION_STOP_ALARM
                }
                context.startService(intent)
            } catch (_: Throwable) {
                try {
                    context.stopService(Intent(context, AlarmPlaybackService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var voiceManager: VoiceManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var prefs: PreferencesManager

    private var chimePhaseRunnable: Runnable? = null
    private var voiceSafetyRunnable: Runnable? = null
    private var maxSoundTimeoutRunnable: Runnable? = null

    private var currentMedicationId: Long = -1L
    private var currentNotificationId: Int = 888888
    private var currentMedicationName: String = "İlaç"
    private var currentDosage: String = ""
    private var currentMealTiming: String = ""
    private var currentScheduledTime: String = ""
    private var currentColorHex: Long = 0xFF1976D2
    private var currentAudioPath: String? = null
    private var currentIsSnooze: Boolean = false
    private var currentIsTest: Boolean = false

    @Volatile
    private var resolvedSpokenName: String = "İlaç"
    private var hasPlayedVoice: Boolean = false
    private var playbackGeneration: Int = 0

    override fun onCreate() {
        super.onCreate()
        prefs = PreferencesManager(this)
        voiceManager = VoiceManager(this)
        AlarmReceiver.createNotificationChannel(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP_ALARM) {
            stopAllAndShutdown()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_START_ALARM) {
            val medId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
            val rawName = intent.getStringExtra(AlarmScheduler.EXTRA_MEDICATION_NAME) ?: "İlaç"
            val dosage = intent.getStringExtra(AlarmScheduler.EXTRA_DOSAGE) ?: ""
            val mealTiming = intent.getStringExtra(AlarmScheduler.EXTRA_MEAL_TIMING) ?: ""
            val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: ""
            val colorHex = intent.getLongExtra(AlarmScheduler.EXTRA_COLOR_HEX, 0xFF1976D2)
            val audioPath = intent.getStringExtra(AlarmScheduler.EXTRA_AUDIO_PATH)
            val isSnooze = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
            val isTest = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_TEST, false)
            val onlyIfIdle = intent.getBooleanExtra(EXTRA_ONLY_IF_IDLE, false)

            val notificationId = if (medId != 0L && medId != -1L) medId.toInt() else 888888

            AlarmReceiver.createNotificationChannel(this)
            val notification = AlarmReceiver.buildAlarmNotification(
                context = this,
                medicationId = if (medId > 0L) medId else 888888L,
                medicationName = rawName,
                dosage = dosage,
                mealTiming = mealTiming,
                scheduledTime = scheduledTime,
                colorHex = colorHex,
                audioPath = audioPath,
                isSnooze = isSnooze,
                isTest = isTest
            )

            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, notificationId, notification, fgType)

            if (onlyIfIdle && isServiceActive && activeMedicationId == medId && activeScheduledTime == scheduledTime) {
                return START_NOT_STICKY
            }

            stopAudioVibrationAndTimers()

            currentMedicationId = medId
            currentNotificationId = notificationId
            currentMedicationName = rawName
            currentDosage = dosage
            currentMealTiming = mealTiming
            currentScheduledTime = scheduledTime
            currentColorHex = colorHex
            currentAudioPath = audioPath
            currentIsSnooze = isSnooze
            currentIsTest = isTest
            resolvedSpokenName = rawName
            hasPlayedVoice = false
            playbackGeneration++

            isServiceActive = true
            activeMedicationId = medId
            activeScheduledTime = scheduledTime

            if (!isTest && scheduledTime.isNotBlank()) {
                loadMatchingMedicationNames(rawName, scheduledTime)
            }

            val canDrawOverlays = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    Settings.canDrawOverlays(this)
                } catch (_: Throwable) {
                    false
                }
            } else {
                true
            }
            val isInteractive = try {
                (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: false
            } catch (_: Throwable) {
                false
            }

            try {
                val activityIntent = AlarmReceiver.createAlarmActivityIntent(
                    context = this,
                    medicationId = if (medId > 0L) medId else 888888L,
                    medicationName = rawName,
                    dosage = dosage,
                    mealTiming = mealTiming,
                    scheduledTime = scheduledTime,
                    colorHex = colorHex,
                    audioPath = audioPath,
                    isSnooze = isSnooze,
                    isTest = isTest
                )
                startActivity(activityIntent)
                AlarmEventLogger.log(
                    context = this,
                    eventType = AlarmEventLogger.TYPE_NOTIFICATION_SHOWN,
                    medicationId = medId,
                    medicationName = rawName,
                    scheduledTime = scheduledTime,
                    details = "AlarmActivity startActivity başarılı (canDrawOverlays=$canDrawOverlays, isInteractive=$isInteractive)."
                )
            } catch (t: Throwable) {
                AlarmEventLogger.log(
                    context = this,
                    eventType = AlarmEventLogger.TYPE_ERROR,
                    medicationId = medId,
                    medicationName = rawName,
                    scheduledTime = scheduledTime,
                    details = "AlarmActivity startActivity hatası: ${t.localizedMessage ?: t::class.java.simpleName} (canDrawOverlays=$canDrawOverlays, isInteractive=$isInteractive)."
                )
            }

            startControlledPlayback(playbackGeneration)
        }

        return START_NOT_STICKY
    }

    private fun hasNotificationsAllowed(): Boolean {
        val postGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return postGranted && NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    private fun loadMatchingMedicationNames(fallbackName: String, scheduledTime: String) {
        Thread {
            try {
                val activeMeds = AppDatabase.getDatabase(this).medicationDao().getActiveMedicationsList()
                val calendar = Calendar.getInstance()
                val names = activeMeds
                    .filter { it.appliesToToday(calendar) && it.parseTimesList().contains(scheduledTime) }
                    .map { it.name }
                    .distinct()
                if (names.isNotEmpty()) {
                    resolvedSpokenName = names.joinToString(" ve ")
                }
            } catch (_: Throwable) {
                resolvedSpokenName = fallbackName
            }
        }.start()
    }

    private fun startControlledPlayback(generation: Int) {
        acquirePartialWakeLock()

        val playOnce = prefs.playAlarmOnce
        val shouldLoop = !playOnce
        val channelPlaysChime = hasNotificationsAllowed()

        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null) {
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val curVol = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
                if (curVol < (maxVol * 0.70f).toInt()) {
                    audioManager.setStreamVolume(AudioManager.STREAM_ALARM, (maxVol * 0.85f).toInt(), 0)
                }
            }
        } catch (_: Throwable) {
        }

        if (channelPlaysChime) {
            // NotificationChannel v12 already plays the short R.raw.alarm_chime once and vibrates.
            // Wait 2.7s for the chime to finish, then either speak voice once or start looping chime if configured.
            chimePhaseRunnable = Runnable {
                if (generation != playbackGeneration) return@Runnable
                if (shouldLoop) {
                    startDirectChimePlayback(generation, loop = true)
                } else {
                    playVoiceReminderOnce(generation)
                }
            }
            handler.postDelayed(chimePhaseRunnable!!, 2700L)
        } else {
            // Notifications are blocked by user: play short chime + vibration directly from service
            try {
                vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (prefs.isVibrationEnabled) {
                    val pattern = longArrayOf(0, 400, 200, 400)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator?.vibrate(pattern, -1)
                    }
                }
            } catch (_: Throwable) {
            }
            startDirectChimePlayback(generation, loop = shouldLoop)
        }

        // Hard limit on sound duration matching notification setTimeoutAfter (60 seconds)
        maxSoundTimeoutRunnable = Runnable {
            if (generation != playbackGeneration) return@Runnable
            handleSoundTimeout()
        }
        handler.postDelayed(maxSoundTimeoutRunnable!!, AlarmReceiver.NOTIFICATION_TIMEOUT_MS)
    }

    private fun startDirectChimePlayback(generation: Int, loop: Boolean) {
        var chimeDone = false
        fun onChimeFinished() {
            if (chimeDone || generation != playbackGeneration) return
            chimeDone = true
            stopChimeAndVibration()
            playVoiceReminderOnce(generation)
        }

        try {
            mediaPlayer?.release()
            mediaPlayer = null
            val player = MediaPlayer.create(this, R.raw.alarm_chime)
            if (player != null) {
                mediaPlayer = player.apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setVolume(1.0f, 1.0f)
                    isLooping = loop
                    setOnCompletionListener {
                        if (!loop) {
                            onChimeFinished()
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        onChimeFinished()
                        true
                    }
                    start()
                }
            } else if (!loop) {
                onChimeFinished()
            }
        } catch (_: Throwable) {
            if (!loop) {
                onChimeFinished()
            }
        }

        if (!loop) {
            chimePhaseRunnable = Runnable {
                onChimeFinished()
            }
            handler.postDelayed(chimePhaseRunnable!!, 2600L)
        }
    }

    private fun playVoiceReminderOnce(generation: Int) {
        if (hasPlayedVoice || generation != playbackGeneration) return
        hasPlayedVoice = true

        if (!prefs.isVoiceEnabled) {
            detachNotificationAndStopSelf()
            return
        }

        voiceSafetyRunnable = Runnable {
            if (generation == playbackGeneration) {
                try {
                    voiceManager?.stopPlayback()
                } catch (_: Throwable) {
                }
                detachNotificationAndStopSelf()
            }
        }
        handler.postDelayed(voiceSafetyRunnable!!, 25_000L)

        try {
            voiceManager?.playCustomAudioOrSpeak(
                audioPath = currentAudioPath,
                fallbackMedicationName = resolvedSpokenName.ifBlank { currentMedicationName },
                dosage = "",
                mealTiming = "",
                onCompleted = {
                    voiceSafetyRunnable?.let { handler.removeCallbacks(it) }
                    if (generation == playbackGeneration) {
                        detachNotificationAndStopSelf()
                    }
                }
            )
        } catch (_: Throwable) {
            voiceSafetyRunnable?.let { handler.removeCallbacks(it) }
            detachNotificationAndStopSelf()
        }
    }

    private fun handleSoundTimeout() {
        val medId = currentMedicationId
        val isTest = currentIsTest
        val medName = currentMedicationName
        val schedTime = currentScheduledTime
        val colorHex = currentColorHex
        val audioPath = currentAudioPath

        stopAudioVibrationAndTimers()
        if (isTest) {
            prefs.clearPendingDueAlarm()
        }

        if (!isTest && prefs.repeatUntilTaken && medId > 0L && medId != 999999L && medName != "İlaç Hatırlatma") {
            AlarmScheduler(this).scheduleSnooze(
                medicationId = medId,
                medicationName = medName,
                dosage = "",
                mealTiming = "",
                scheduledTime = schedTime,
                colorHex = colorHex,
                audioPath = audioPath,
                delayMinutes = prefs.snoozeMinutes
            )
            AlarmEventLogger.log(
                context = this,
                eventType = AlarmEventLogger.TYPE_NEXT_SCHEDULED,
                medicationId = medId,
                medicationName = medName,
                scheduledTime = schedTime,
                details = "Süre dolduğu için ses durduruldu ve ${prefs.snoozeMinutes} dk sonraya otomatik ertelendi."
            )
        }

        MedicationWidgetProvider.updateAllWidgets(this)
        sendBroadcast(Intent(ACTION_ALARM_DISMISSED).apply { setPackage(packageName) })
        stopAllAndShutdown()
    }

    /**
     * Detaches the notification so it stays visible, swipeable (setDeleteIntent active on all Android versions),
     * and subject to setTimeoutAfter(60s), while stopping the foreground service & releasing WakeLock.
     */
    private fun detachNotificationAndStopSelf() {
        playbackGeneration++
        isServiceActive = false
        activeMedicationId = -1L
        activeScheduledTime = ""

        stopAudioVibrationAndTimers()

        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun stopChimeAndVibration() {
        try {
            chimePhaseRunnable?.let { handler.removeCallbacks(it) }
            chimePhaseRunnable = null
            mediaPlayer?.let {
                try {
                    if (it.isPlaying) it.stop()
                } catch (_: Throwable) {
                }
                try {
                    it.release()
                } catch (_: Throwable) {
                }
            }
            mediaPlayer = null
        } catch (_: Throwable) {
        }
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun stopAudioVibrationAndTimers() {
        chimePhaseRunnable?.let { handler.removeCallbacks(it) }
        chimePhaseRunnable = null
        voiceSafetyRunnable?.let { handler.removeCallbacks(it) }
        voiceSafetyRunnable = null
        maxSoundTimeoutRunnable?.let { handler.removeCallbacks(it) }
        maxSoundTimeoutRunnable = null

        stopChimeAndVibration()
        try {
            voiceManager?.stopPlayback()
        } catch (_: Throwable) {
        }
        releaseWakeLockSafely()
    }

    private fun stopAllAndShutdown() {
        playbackGeneration++
        isServiceActive = false
        activeMedicationId = -1L
        activeScheduledTime = ""

        stopAudioVibrationAndTimers()

        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(currentNotificationId)
            if (currentMedicationId > 0L) {
                nm?.cancel(currentMedicationId.toInt())
            }
            nm?.cancel(888888)
        } catch (_: Throwable) {
        }

        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun acquirePartialWakeLock() {
        releaseWakeLockSafely()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MedicationReminder:PlaybackWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(AlarmReceiver.NOTIFICATION_TIMEOUT_MS + 5_000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLockSafely() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceActive = false
        activeMedicationId = -1L
        activeScheduledTime = ""
        stopAudioVibrationAndTimers()
        try {
            voiceManager?.release()
        } catch (_: Throwable) {
        }
        voiceManager = null
    }
}
