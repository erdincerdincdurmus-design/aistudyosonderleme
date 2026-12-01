package com.example.alarm

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.AlarmEventLogger
import com.example.data.AppDatabase
import com.example.data.PreferencesManager
import com.example.data.model.IntakeLog
import com.example.data.model.Medication
import com.example.data.repository.MedicationRepository
import com.example.widget.MedicationWidgetProvider
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class AlarmReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "medication_alarm_channel_v12"
        const val CHANNEL_NAME = "İlaç Hatırlatıcı Alarmları"
        const val NOTIFICATION_TIMEOUT_MS = 60_000L

        const val ACTION_ALARM_MARK_TAKEN = "com.example.ACTION_ALARM_MARK_TAKEN"
        const val ACTION_ALARM_SNOOZE_NOW = "com.example.ACTION_ALARM_SNOOZE_NOW"
        const val ACTION_ALARM_SILENCE = "com.example.ACTION_ALARM_SILENCE"
        const val ACTION_ALARM_DISMISSED_BY_SWIPE = "com.example.ACTION_ALARM_DISMISSED_BY_SWIPE"

        fun getAlarmSoundUri(context: Context): Uri {
            return Uri.parse("android.resource://${context.packageName}/${R.raw.alarm_chime}")
        }

        fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val notificationManager =
                    context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                val legacyChannels = listOf(
                    "medication_alarm_channel",
                    "medication_alarm_channel_v1",
                    "medication_alarm_channel_v2",
                    "medication_alarm_channel_v3",
                    "medication_alarm_channel_v4",
                    "medication_alarm_channel_v5",
                    "medication_alarm_channel_v6",
                    "medication_alarm_channel_v7",
                    "medication_silent_alarm_channel_v10",
                    "medication_alarm_channel_v11"
                )
                for (chId in legacyChannels) {
                    try {
                        notificationManager.deleteNotificationChannel(chId)
                    } catch (_: Throwable) {
                    }
                }

                // Channel v12 uses the app's own short raw chime (R.raw.alarm_chime),
                // NEVER the phone's default wake-up alarm melody (RingtoneManager.TYPE_ALARM).
                val alarmAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Yüksek öncelikli tam ekran ilaç hatırlatıcı alarmları"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400)
                    setSound(getAlarmSoundUri(context), alarmAttributes)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                notificationManager.createNotificationChannel(channel)
            }
        }

        fun createAlarmActivityIntent(
            context: Context,
            medicationId: Long,
            medicationName: String,
            dosage: String,
            mealTiming: String,
            scheduledTime: String,
            colorHex: Long,
            audioPath: String?,
            isSnooze: Boolean,
            isTest: Boolean
        ): Intent {
            return Intent(context, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_DOSAGE, dosage)
                putExtra(AlarmScheduler.EXTRA_MEAL_TIMING, mealTiming)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_COLOR_HEX, colorHex)
                putExtra(AlarmScheduler.EXTRA_AUDIO_PATH, audioPath)
                putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, isSnooze)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
            }
        }

        fun buildAlarmNotification(
            context: Context,
            medicationId: Long,
            medicationName: String,
            dosage: String,
            mealTiming: String,
            scheduledTime: String,
            colorHex: Long,
            audioPath: String?,
            isSnooze: Boolean,
            isTest: Boolean
        ): Notification {
            createNotificationChannel(context)
            val notificationId = if (medicationId != 0L && medicationId != -1L) medicationId.toInt() else 888888
            val alarmSoundUri = getAlarmSoundUri(context)

            val alarmActivityIntent = createAlarmActivityIntent(
                context = context,
                medicationId = medicationId,
                medicationName = medicationName,
                dosage = dosage,
                mealTiming = mealTiming,
                scheduledTime = scheduledTime,
                colorHex = colorHex,
                audioPath = audioPath,
                isSnooze = isSnooze,
                isTest = isTest
            )

            val fullScreenPendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                alarmActivityIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val markTakenIntent = Intent(context, AlarmReceiver::class.java).apply {
                action = ACTION_ALARM_MARK_TAKEN
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
            }
            val markTakenPendingIntent = PendingIntent.getBroadcast(
                context,
                (medicationId * 1000 + 701).toInt(),
                markTakenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val snoozeNowIntent = Intent(context, AlarmReceiver::class.java).apply {
                action = ACTION_ALARM_SNOOZE_NOW
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_DOSAGE, dosage)
                putExtra(AlarmScheduler.EXTRA_MEAL_TIMING, mealTiming)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_COLOR_HEX, colorHex)
                putExtra(AlarmScheduler.EXTRA_AUDIO_PATH, audioPath)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
            }
            val snoozeNowPendingIntent = PendingIntent.getBroadcast(
                context,
                (medicationId * 1000 + 702).toInt(),
                snoozeNowIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val silenceIntent = Intent(context, AlarmReceiver::class.java).apply {
                action = ACTION_ALARM_SILENCE
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
            }
            val silencePendingIntent = PendingIntent.getBroadcast(
                context,
                (medicationId * 1000 + 703).toInt(),
                silenceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val deleteIntent = Intent(context, AlarmReceiver::class.java).apply {
                action = ACTION_ALARM_DISMISSED_BY_SWIPE
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, medicationId)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, medicationName)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_IS_TEST, isTest)
            }
            val deletePendingIntent = PendingIntent.getBroadcast(
                context,
                (medicationId * 1000 + 704).toInt(),
                deleteIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = when {
                isTest -> "Test: İlaç vakti: $medicationName"
                isSnooze -> "Tekrar: İlaç vakti: $medicationName"
                else -> "İlaç vakti: $medicationName"
            }
            val primaryBannerText = "İlaç vakti: $medicationName. İçtim / Ertele"
            val expandedText = buildString {
                append(primaryBannerText)
                val meta = listOfNotNull(
                    dosage.takeIf { it.isNotBlank() },
                    mealTiming.takeIf { it.isNotBlank() },
                    scheduledTime.takeIf { it.isNotBlank() }?.let { "Saat: $it" }
                )
                if (meta.isNotEmpty()) {
                    append("\n")
                    append(meta.joinToString(" • "))
                }
            }

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText(primaryBannerText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .setContentIntent(fullScreenPendingIntent)
                .setDeleteIntent(deletePendingIntent)
                .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
                .setSound(alarmSoundUri, AudioManager.STREAM_ALARM)
                .setVibrate(longArrayOf(0, 400, 200, 400))
                .setAutoCancel(true)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .addAction(0, "İçtim", markTakenPendingIntent)
                .addAction(0, "Ertele", snoozeNowPendingIntent)
                .addAction(0, "Sustur", silencePendingIntent)
                .build()
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_ALARM_MARK_TAKEN -> {
                handleMarkTakenAction(context, intent)
                return
            }
            ACTION_ALARM_SNOOZE_NOW -> {
                handleSnoozeAction(context, intent)
                return
            }
            ACTION_ALARM_SILENCE -> {
                handleSilenceAction(context, intent, cancelNotification = true)
                return
            }
            ACTION_ALARM_DISMISSED_BY_SWIPE -> {
                handleSilenceAction(context, intent, cancelNotification = false)
                return
            }
        }

        // Acquire short partial WakeLock while scheduling next occurrence, reading DB, and starting AlarmPlaybackService
        var receiverWakeLock: PowerManager.WakeLock? = null
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            receiverWakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MedicationReminder:ReceiverWakeLock"
            )
            receiverWakeLock?.acquire(15_000L)
        } catch (_: Throwable) {
        }

        try {
            val medicationId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
            val isTest = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_TEST, false)
            val rawName = intent.getStringExtra(AlarmScheduler.EXTRA_MEDICATION_NAME) ?: ""
            val dosage = intent.getStringExtra(AlarmScheduler.EXTRA_DOSAGE) ?: "1 Tablet"
            val mealTiming = intent.getStringExtra(AlarmScheduler.EXTRA_MEAL_TIMING) ?: "Tok Karna"
            val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: ""
            val colorHex = intent.getLongExtra(AlarmScheduler.EXTRA_COLOR_HEX, 0xFF1976D2)
            val audioPath = intent.getStringExtra(AlarmScheduler.EXTRA_AUDIO_PATH)
            val isSnooze = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)

            val fallbackName = rawName.ifBlank {
                if (isTest) "Örnek İlaç (Test)" else "İlaç (#$medicationId)"
            }

            val scheduler = AlarmScheduler(context)

            // 1. AT THE VERY START of onReceive (BEFORE ANY database read!):
            // Schedule the next occurrence directly from Intent extras for regular alarms.
            val nextScheduleOutcome = if (!isTest && !isSnooze && medicationId > 0L && medicationId != 999999L) {
                scheduler.scheduleNextOccurrenceFromIntent(intent)
            } else {
                null
            }

            AlarmEventLogger.log(
                context = context,
                eventType = AlarmEventLogger.TYPE_TRIGGERED,
                medicationId = medicationId,
                medicationName = fallbackName,
                scheduledTime = scheduledTime,
                details = when {
                    isTest -> "Test alarmı tetiklendi."
                    isSnooze -> "Erteleme alarmı tetiklendi (Saat: $scheduledTime)."
                    else -> "Zamanlanmış alarm tetiklendi (Saat: $scheduledTime)."
                }
            )

            if (nextScheduleOutcome != null) {
                if (nextScheduleOutcome.success) {
                    val formattedNext = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
                        .format(Date(nextScheduleOutcome.triggerAtMillis))
                    AlarmEventLogger.log(
                        context = context,
                        eventType = AlarmEventLogger.TYPE_NEXT_SCHEDULED,
                        medicationId = medicationId,
                        medicationName = fallbackName,
                        scheduledTime = scheduledTime,
                        details = "Bir sonraki alarm veritabanı okunmadan önce $formattedNext için kuruldu (${nextScheduleOutcome.methodUsed})."
                    )
                } else {
                    AlarmEventLogger.log(
                        context = context,
                        eventType = AlarmEventLogger.TYPE_ERROR,
                        medicationId = medicationId,
                        medicationName = fallbackName,
                        scheduledTime = scheduledTime,
                        details = "Bir sonraki alarm kurulamadı: ${nextScheduleOutcome.error ?: "Bilinmeyen hata"}"
                    )
                }
            }

            val prefs = PreferencesManager(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (isTest) {
                startAlarmServiceOrFallback(
                    context = context,
                    notificationManager = nm,
                    medicationId = if (medicationId > 0) medicationId else 888888L,
                    medicationName = fallbackName,
                    dosage = dosage,
                    mealTiming = mealTiming,
                    scheduledTime = scheduledTime.ifBlank { "12:00" },
                    colorHex = colorHex,
                    audioPath = audioPath,
                    isSnooze = false,
                    isTest = true
                )
                return
            }

            // Reject phantom / invalid negative IDs only
            if (medicationId == 999999L || medicationId <= 0L) {
                scheduler.cancelPhantom999999()
                if (prefs.pendingDueMedicationId == 999999L || prefs.pendingDueMedicationId <= 0L) {
                    prefs.clearPendingDueAlarm()
                }
                nm.cancel(999999)
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_CANCELLED,
                    medicationId = medicationId,
                    medicationName = fallbackName,
                    scheduledTime = scheduledTime,
                    details = "Geçersiz/eski alarm kimliği engellendi (ID=$medicationId)."
                )
                return
            }

            // 2. Database verification:
            // CRITICAL: On DB read error OR if record is not found (med == null),
            // DO NOT cancel the alarm and STILL trigger notification/playback using Intent extras.
            var dbErrorMessage: String? = null
            val med: Medication? = try {
                AppDatabase.getDatabase(context).medicationDao().getMedicationByIdSync(medicationId)
            } catch (t: Throwable) {
                dbErrorMessage = t.localizedMessage ?: t::class.java.simpleName
                null
            }

            if (dbErrorMessage != null) {
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_ERROR,
                    medicationId = medicationId,
                    medicationName = fallbackName,
                    scheduledTime = scheduledTime,
                    details = "Veritabanı okuma hatası ($dbErrorMessage). Alarm iptal edilmedi, bildirim yine de gösteriliyor."
                )
            } else if (med == null) {
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_ERROR,
                    medicationId = medicationId,
                    medicationName = fallbackName,
                    scheduledTime = scheduledTime,
                    details = "Veritabanında kayıt bulunamadı (ID=$medicationId). Alarm iptal edilmedi, bildirim yine de gösteriliyor."
                )
            } else if (!med.isActive) {
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_SKIPPED,
                    medicationId = medicationId,
                    medicationName = med.name,
                    scheduledTime = scheduledTime,
                    details = "İptal/Atlama nedeni: İlaç pasif durumda (${med.name})."
                )
                return
            }

            // 3. Check if already taken today (if DB read fails, treat as not taken and STILL notify)
            if (med != null) {
                val todayStr = MedicationRepository.getTodayDateString()
                var intakeReadError: String? = null
                val isAlreadyTaken = try {
                    AppDatabase.getDatabase(context)
                        .intakeLogDao()
                        .getSpecificLogSync(medicationId, scheduledTime, todayStr)?.isTaken == true
                } catch (t: Throwable) {
                    intakeReadError = t.localizedMessage ?: t::class.java.simpleName
                    false
                }

                if (intakeReadError != null) {
                    AlarmEventLogger.log(
                        context = context,
                        eventType = AlarmEventLogger.TYPE_ERROR,
                        medicationId = medicationId,
                        medicationName = med.name,
                        scheduledTime = scheduledTime,
                        details = "Alım geçmişi okunamadı ($intakeReadError). Güvenlik için bildirim yine de gösteriliyor."
                    )
                } else if (isAlreadyTaken) {
                    scheduler.cancelSnooze(medicationId)
                    if (prefs.pendingDueMedicationId == medicationId) {
                        prefs.clearPendingDueAlarm()
                    }
                    nm.cancel(medicationId.toInt())
                    AlarmEventLogger.log(
                        context = context,
                        eventType = AlarmEventLogger.TYPE_SKIPPED,
                        medicationId = medicationId,
                        medicationName = med.name,
                        scheduledTime = scheduledTime,
                        details = "Atlandı: Bugünkü doz ($scheduledTime) zaten alınmış."
                    )
                    return
                }
            }

            val resolvedName = med?.name?.ifBlank { fallbackName } ?: fallbackName
            val resolvedDosage = med?.dosage?.ifBlank { dosage } ?: dosage
            val resolvedMeal = med?.mealTiming?.ifBlank { mealTiming } ?: mealTiming
            val resolvedColor = med?.colorHex ?: colorHex
            val resolvedAudio = med?.customAudioPath ?: audioPath

            prefs.setPendingDueAlarm(
                id = medicationId,
                name = resolvedName,
                time = scheduledTime,
                colorHex = resolvedColor,
                audioPath = resolvedAudio
            )
            MedicationWidgetProvider.updateAllWidgets(context)

            startAlarmServiceOrFallback(
                context = context,
                notificationManager = nm,
                medicationId = medicationId,
                medicationName = resolvedName,
                dosage = resolvedDosage,
                mealTiming = resolvedMeal,
                scheduledTime = scheduledTime,
                colorHex = resolvedColor,
                audioPath = resolvedAudio,
                isSnooze = isSnooze,
                isTest = false
            )
        } finally {
            try {
                if (receiverWakeLock?.isHeld == true) {
                    receiverWakeLock.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Same behavior as AlarmActivity.confirmMedicationTaken():
     * stops audio & vibration, cancels notification, cancels snooze, records IntakeLog for all matching meds.
     */
    private fun handleMarkTakenAction(context: Context, intent: Intent) {
        val medicationId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
        val medicationName = intent.getStringExtra(AlarmScheduler.EXTRA_MEDICATION_NAME) ?: "İlaç"
        val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: ""
        val isTest = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_TEST, false)

        val prefs = PreferencesManager(context)
        prefs.clearPendingDueAlarm()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(if (medicationId > 0L) medicationId.toInt() else 888888)
        nm?.cancel(888888)

        AlarmPlaybackService.stopAlarm(context)
        context.sendBroadcast(
            Intent(AlarmPlaybackService.ACTION_ALARM_DISMISSED).apply {
                setPackage(context.packageName)
            }
        )

        if (isTest || medicationId <= 0L || medicationId == 999999L) {
            return
        }

        val scheduler = AlarmScheduler(context)
        scheduler.cancelSnooze(medicationId)

        val pendingResult = goAsync()
        Thread {
            try {
                val db = AppDatabase.getDatabase(context)
                val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                val logTime = scheduledTime.ifBlank {
                    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                }
                val activeMeds = db.medicationDao().getActiveMedicationsList()
                val calendar = Calendar.getInstance()
                val matchingMeds = activeMeds.filter {
                    it.appliesToToday(calendar) && it.parseTimesList().contains(scheduledTime)
                }

                if (matchingMeds.isNotEmpty()) {
                    for (med in matchingMeds) {
                        scheduler.cancelSnooze(med.id)
                        db.intakeLogDao().insertLogSync(
                            IntakeLog(
                                medicationId = med.id,
                                medicationName = med.name,
                                scheduledTime = logTime,
                                dateString = todayStr,
                                takenTimestamp = System.currentTimeMillis(),
                                isTaken = true
                            )
                        )
                    }
                } else {
                    db.intakeLogDao().insertLogSync(
                        IntakeLog(
                            medicationId = medicationId,
                            medicationName = medicationName,
                            scheduledTime = logTime,
                            dateString = todayStr,
                            takenTimestamp = System.currentTimeMillis(),
                            isTaken = true
                        )
                    )
                }
            } catch (_: Throwable) {
            } finally {
                MedicationWidgetProvider.updateAllWidgets(context)
                pendingResult.finish()
            }
        }.start()
    }

    /**
     * Same behavior as AlarmActivity.snoozeAlarm():
     * stops audio & vibration, cancels notification, and schedules repeat snooze alarm.
     */
    private fun handleSnoozeAction(context: Context, intent: Intent) {
        val medicationId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
        val medicationName = intent.getStringExtra(AlarmScheduler.EXTRA_MEDICATION_NAME) ?: "İlaç"
        val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: ""
        val colorHex = intent.getLongExtra(AlarmScheduler.EXTRA_COLOR_HEX, 0xFF1976D2)
        val audioPath = intent.getStringExtra(AlarmScheduler.EXTRA_AUDIO_PATH)
        val isTest = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_TEST, false)

        val prefs = PreferencesManager(context)
        if (isTest) {
            prefs.clearPendingDueAlarm()
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(if (medicationId > 0L) medicationId.toInt() else 888888)
        nm?.cancel(888888)

        AlarmPlaybackService.stopAlarm(context)
        context.sendBroadcast(
            Intent(AlarmPlaybackService.ACTION_ALARM_DISMISSED).apply {
                setPackage(context.packageName)
            }
        )

        if (!isTest && medicationId > 0L && medicationId != 999999L && medicationName != "İlaç Hatırlatma") {
            AlarmScheduler(context).scheduleSnooze(
                medicationId = medicationId,
                medicationName = medicationName,
                dosage = "",
                mealTiming = "",
                scheduledTime = scheduledTime,
                colorHex = colorHex,
                audioPath = audioPath,
                delayMinutes = prefs.snoozeMinutes
            )
        }
        MedicationWidgetProvider.updateAllWidgets(context)
    }

    /**
     * Triggered by "Sustur" action button or notification swipe/dismiss (setDeleteIntent):
     * immediately stops sound & vibration and closes AlarmActivity if visible.
     */
    private fun handleSilenceAction(context: Context, intent: Intent, cancelNotification: Boolean) {
        val medicationId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
        val isTest = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_TEST, false)
        val prefs = PreferencesManager(context)
        if (isTest) {
            prefs.clearPendingDueAlarm()
        }

        if (cancelNotification) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(if (medicationId > 0L) medicationId.toInt() else 888888)
            nm?.cancel(888888)
        }

        AlarmPlaybackService.stopAlarm(context)
        context.sendBroadcast(
            Intent(AlarmPlaybackService.ACTION_ALARM_DISMISSED).apply {
                setPackage(context.packageName)
            }
        )
        MedicationWidgetProvider.updateAllWidgets(context)
    }

    private fun startAlarmServiceOrFallback(
        context: Context,
        notificationManager: NotificationManager,
        medicationId: Long,
        medicationName: String,
        dosage: String,
        mealTiming: String,
        scheduledTime: String,
        colorHex: Long,
        audioPath: String?,
        isSnooze: Boolean,
        isTest: Boolean
    ) {
        createNotificationChannel(context)

        val hasPostPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()

        try {
            AlarmPlaybackService.startAlarm(
                context = context,
                medicationId = medicationId,
                medicationName = medicationName,
                dosage = dosage,
                mealTiming = mealTiming,
                scheduledTime = scheduledTime,
                colorHex = colorHex,
                audioPath = audioPath,
                isSnooze = isSnooze,
                isTest = isTest,
                onlyIfIdle = false
            )

            val fullScreenAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    notificationManager.canUseFullScreenIntent()
                } catch (_: Throwable) {
                    true
                }
            } else {
                true
            }

            if (!hasPostPermission || !notificationsEnabled) {
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_ERROR,
                    medicationId = medicationId,
                    medicationName = medicationName,
                    scheduledTime = scheduledTime,
                    details = "Bildirim izni kapalı olduğu için görsel bildirim gizlendi, sesli uyarı servisi çalıştırıldı."
                )
            } else {
                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_NOTIFICATION_SHOWN,
                    medicationId = medicationId,
                    medicationName = medicationName,
                    scheduledTime = scheduledTime,
                    details = "v12 kanalıyla kısa zil sesli bildirim (İçtim/Ertele/Sustur) gösterildi (Tam ekran izni=${if (fullScreenAllowed) "Açık" else "Kapalı"})."
                )
            }
        } catch (t: Throwable) {
            if (hasPostPermission && notificationsEnabled) {
                try {
                    val notification = buildAlarmNotification(
                        context = context,
                        medicationId = medicationId,
                        medicationName = medicationName,
                        dosage = dosage,
                        mealTiming = mealTiming,
                        scheduledTime = scheduledTime,
                        colorHex = colorHex,
                        audioPath = audioPath,
                        isSnooze = isSnooze,
                        isTest = isTest
                    )
                    notificationManager.notify(medicationId.toInt(), notification)
                } catch (_: Throwable) {
                }
            }
            AlarmEventLogger.log(
                context = context,
                eventType = AlarmEventLogger.TYPE_ERROR,
                medicationId = medicationId,
                medicationName = medicationName,
                scheduledTime = scheduledTime,
                details = "Servis başlatma hatası (${t.localizedMessage ?: t::class.java.simpleName}); yedek bildirim gösterildi."
            )
        }
    }
}
