package com.example.widget

import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R
import com.example.alarm.AlarmActivity
import com.example.alarm.AlarmPlaybackService
import com.example.alarm.AlarmScheduler
import com.example.data.AlarmEventLogger
import com.example.data.AppDatabase
import com.example.data.PreferencesManager
import com.example.data.model.IntakeLog
import com.example.data.model.Medication
import com.example.data.repository.MedicationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MedicationWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_MARK_TAKEN = "com.example.widget.ACTION_WIDGET_MARK_TAKEN"

        private data class WidgetDose(
            val medication: Medication,
            val scheduledTime: String,
            val isTaken: Boolean,
            val logicalMinutes: Int,
            val isDueOrOverdue: Boolean
        )

        fun updateAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val componentName = ComponentName(appContext, MedicationWidgetProvider::class.java)
            val widgetIds = manager.getAppWidgetIds(componentName)
            if (widgetIds.isEmpty()) return

            CoroutineScope(Dispatchers.IO).launch {
                updateAllWidgetsSync(appContext, widgetIds)
            }
        }

        private suspend fun updateAllWidgetsSync(context: Context, appWidgetIds: IntArray) {
            if (appWidgetIds.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val views = buildRemoteViews(context)
            for (appWidgetId in appWidgetIds) {
                try {
                    manager.updateAppWidget(appWidgetId, views)
                } catch (_: Throwable) {
                }
            }
        }

        private suspend fun buildRemoteViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.medication_widget_2x2)
            val prefs = PreferencesManager(context)
            val db = AppDatabase.getDatabase(context)
            val todayStr = MedicationRepository.getTodayDateString()

            val activeMeds = try {
                db.medicationDao().getActiveMedicationsSync()
            } catch (_: Throwable) {
                emptyList()
            }

            val todayLogs = try {
                db.intakeLogDao().getLogsForDateSync(todayStr)
            } catch (_: Throwable) {
                emptyList()
            }

            val calendar = Calendar.getInstance()
            val currentMinutesOfDay =
                calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)

            val todayDoses = mutableListOf<WidgetDose>()
            for (med in activeMeds) {
                if (!med.appliesToToday(calendar)) continue
                val medTimes = med.parseTimesList()
                val firstParts = medTimes.firstOrNull()?.split(":")
                val firstMinutes = (firstParts?.getOrNull(0)?.toIntOrNull() ?: 8) * 60 +
                    (firstParts?.getOrNull(1)?.toIntOrNull() ?: 0)

                for (timeStr in medTimes) {
                    val isTaken = todayLogs.any {
                        it.medicationId == med.id && it.scheduledTime == timeStr && it.isTaken
                    }
                    val parts = timeStr.split(":")
                    val h = parts.getOrNull(0)?.toIntOrNull() ?: 8
                    val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    val rawMinutes = h * 60 + m
                    val logicalMinutes = if (rawMinutes < firstMinutes) rawMinutes + 1440 else rawMinutes
                    val isDueOrOverdue = !isTaken && (currentMinutesOfDay >= logicalMinutes)

                    todayDoses.add(
                        WidgetDose(
                            medication = med,
                            scheduledTime = timeStr,
                            isTaken = isTaken,
                            logicalMinutes = logicalMinutes,
                            isDueOrOverdue = isDueOrOverdue
                        )
                    )
                }
            }

            // Check if there is an active pending alarm from today that hasn't been confirmed yet
            var pendingMed: Medication? = null
            var pendingTime = ""
            if (prefs.isPendingDueAlarm &&
                (prefs.pendingDueDate.isBlank() || prefs.pendingDueDate == todayStr)
            ) {
                val candidate = activeMeds.find { it.id == prefs.pendingDueMedicationId }
                if (candidate != null) {
                    val time = prefs.pendingDueScheduledTime
                    val alreadyTaken = todayLogs.any {
                        it.medicationId == candidate.id && it.scheduledTime == time && it.isTaken
                    }
                    if (!alreadyTaken) {
                        pendingMed = candidate
                        pendingTime = time
                    }
                }
            }

            val sortedDueDoses = todayDoses
                .filter { it.isDueOrOverdue }
                .sortedBy { it.logicalMinutes }

            val sortedUpcomingDoses = todayDoses
                .filter { !it.isTaken && !it.isDueOrOverdue }
                .sortedBy { it.logicalMinutes }

            when {
                // State 1: Due or pending unconfirmed dose -> Alert card + huge name + quick confirm button
                pendingMed != null || sortedDueDoses.isNotEmpty() -> {
                    val targetTime = if (pendingMed != null) {
                        pendingTime
                    } else {
                        sortedDueDoses.first().scheduledTime
                    }
                    val dueGroup = todayDoses.filter {
                        !it.isTaken && it.scheduledTime == targetTime
                    }
                    val primaryMed = pendingMed ?: dueGroup.firstOrNull()?.medication
                        ?: sortedDueDoses.first().medication
                    val namesText = if (dueGroup.isNotEmpty()) {
                        dueGroup.map { it.medication.name }.distinct().joinToString(", ")
                    } else {
                        primaryMed.name
                    }

                    views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_alert)
                    views.setTextViewText(R.id.widget_status, "İLAÇ VAKTİ!")
                    views.setTextColor(R.id.widget_status, Color.parseColor("#F87171"))
                    views.setTextViewText(R.id.widget_med_name, namesText)
                    views.setTextColor(R.id.widget_med_name, Color.WHITE)
                    views.setTextViewText(
                        R.id.widget_time,
                        if (targetTime.isNotBlank()) "Saat: $targetTime" else "Şimdi Alınız"
                    )
                    views.setTextColor(R.id.widget_time, Color.parseColor("#38BDF8"))

                    views.setViewVisibility(R.id.widget_btn_taken, View.VISIBLE)
                    views.setOnClickPendingIntent(
                        R.id.widget_btn_taken,
                        createMarkTakenPendingIntent(context, primaryMed, targetTime)
                    )
                    views.setOnClickPendingIntent(
                        R.id.widget_root,
                        createAlarmActivityPendingIntent(context, primaryMed, targetTime)
                    )
                }

                // State 2: Upcoming untaken dose today
                sortedUpcomingDoses.isNotEmpty() -> {
                    val firstUpcoming = sortedUpcomingDoses.first()
                    val groupNames = sortedUpcomingDoses
                        .filter { it.scheduledTime == firstUpcoming.scheduledTime }
                        .map { it.medication.name }
                        .distinct()
                        .joinToString(", ")

                    views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_default)
                    views.setTextViewText(R.id.widget_status, "SIRADAKİ İLAÇ")
                    views.setTextColor(R.id.widget_status, Color.parseColor("#0284C7"))
                    views.setTextViewText(R.id.widget_med_name, groupNames)
                    views.setTextColor(R.id.widget_med_name, Color.parseColor("#0F172A"))
                    views.setTextViewText(R.id.widget_time, "Saat: ${firstUpcoming.scheduledTime}")
                    views.setTextColor(R.id.widget_time, Color.parseColor("#0369A1"))

                    views.setViewVisibility(R.id.widget_btn_taken, View.GONE)
                    views.setOnClickPendingIntent(
                        R.id.widget_root,
                        createMainActivityPendingIntent(context)
                    )
                }

                // State 3: Active medications exist and all doses for today are taken
                activeMeds.isNotEmpty() && todayDoses.isNotEmpty() -> {
                    views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_done)
                    views.setTextViewText(R.id.widget_status, "✓ TÜMÜ ALINDI")
                    views.setTextColor(R.id.widget_status, Color.parseColor("#15803D"))
                    views.setTextViewText(R.id.widget_med_name, "Harika!")
                    views.setTextColor(R.id.widget_med_name, Color.parseColor("#14532D"))
                    views.setTextViewText(R.id.widget_time, "Bugün başka ilaç yok")
                    views.setTextColor(R.id.widget_time, Color.parseColor("#166534"))

                    views.setViewVisibility(R.id.widget_btn_taken, View.GONE)
                    views.setOnClickPendingIntent(
                        R.id.widget_root,
                        createMainActivityPendingIntent(context)
                    )
                }

                // State 3b: Active medications exist, none scheduled for today
                activeMeds.isNotEmpty() -> {
                    views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_done)
                    views.setTextViewText(R.id.widget_status, "BUGÜN İLAÇ YOK")
                    views.setTextColor(R.id.widget_status, Color.parseColor("#15803D"))
                    views.setTextViewText(R.id.widget_med_name, "Dinlenme Günü")
                    views.setTextColor(R.id.widget_med_name, Color.parseColor("#14532D"))
                    views.setTextViewText(R.id.widget_time, "Açmak için dokunun")
                    views.setTextColor(R.id.widget_time, Color.parseColor("#166534"))

                    views.setViewVisibility(R.id.widget_btn_taken, View.GONE)
                    views.setOnClickPendingIntent(
                        R.id.widget_root,
                        createMainActivityPendingIntent(context)
                    )
                }

                // State 4: No active medications configured yet
                else -> {
                    views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_default)
                    views.setTextViewText(R.id.widget_status, "İlaç Hatırlatıcı")
                    views.setTextColor(R.id.widget_status, Color.parseColor("#0284C7"))
                    views.setTextViewText(R.id.widget_med_name, "İlaç Yok")
                    views.setTextColor(R.id.widget_med_name, Color.parseColor("#0F172A"))
                    views.setTextViewText(R.id.widget_time, "Eklemek için dokunun")
                    views.setTextColor(R.id.widget_time, Color.parseColor("#475569"))

                    views.setViewVisibility(R.id.widget_btn_taken, View.GONE)
                    views.setOnClickPendingIntent(
                        R.id.widget_root,
                        createMainActivityPendingIntent(context)
                    )
                }
            }

            return views
        }

        private fun createMainActivityPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                61001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createAlarmActivityPendingIntent(
            context: Context,
            med: Medication,
            scheduledTime: String
        ): PendingIntent {
            val intent = Intent(context, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, med.id)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, med.name)
                putExtra(AlarmScheduler.EXTRA_DOSAGE, med.dosage)
                putExtra(AlarmScheduler.EXTRA_MEAL_TIMING, med.mealTiming)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
                putExtra(AlarmScheduler.EXTRA_COLOR_HEX, med.colorHex)
                putExtra(AlarmScheduler.EXTRA_AUDIO_PATH, med.customAudioPath)
                putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, true)
                putExtra(AlarmScheduler.EXTRA_FROM_PENDING_CHECK, false)
            }
            return PendingIntent.getActivity(
                context,
                61002,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createMarkTakenPendingIntent(
            context: Context,
            med: Medication,
            scheduledTime: String
        ): PendingIntent {
            val intent = Intent(context, MedicationWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_MARK_TAKEN
                putExtra(AlarmScheduler.EXTRA_MEDICATION_ID, med.id)
                putExtra(AlarmScheduler.EXTRA_MEDICATION_NAME, med.name)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME, scheduledTime)
            }
            return PendingIntent.getBroadcast(
                context,
                61003,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                updateAllWidgetsSync(context.applicationContext, appWidgetIds)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_MARK_TAKEN) {
            handleWidgetMarkTaken(context.applicationContext, intent)
        }
    }

    private fun handleWidgetMarkTaken(context: Context, intent: Intent) {
        val medicationId = intent.getLongExtra(AlarmScheduler.EXTRA_MEDICATION_ID, -1L)
        val medicationName = intent.getStringExtra(AlarmScheduler.EXTRA_MEDICATION_NAME) ?: "İlaç"
        val scheduledTime = intent.getStringExtra(AlarmScheduler.EXTRA_SCHEDULED_TIME) ?: ""

        val prefs = PreferencesManager(context)
        prefs.clearPendingDueAlarm()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (medicationId > 0L) {
            nm?.cancel(medicationId.toInt())
        }
        nm?.cancel(888888)

        AlarmPlaybackService.stopAlarm(context)
        context.sendBroadcast(
            Intent(AlarmPlaybackService.ACTION_ALARM_DISMISSED).apply {
                setPackage(context.packageName)
            }
        )

        if (medicationId <= 0L || medicationId == 999999L) {
            updateAllWidgets(context)
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val scheduler = AlarmScheduler(context)
                scheduler.cancelSnooze(medicationId)

                val db = AppDatabase.getDatabase(context)
                val todayStr = MedicationRepository.getTodayDateString()
                val logTime = scheduledTime.ifBlank {
                    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                }

                val activeMeds = db.medicationDao().getActiveMedicationsSync()
                val calendar = Calendar.getInstance()
                val matchingMeds = activeMeds.filter {
                    it.appliesToToday(calendar) && it.parseTimesList().contains(scheduledTime)
                }

                if (matchingMeds.isNotEmpty()) {
                    for (med in matchingMeds) {
                        scheduler.cancelSnooze(med.id)
                        nm?.cancel(med.id.toInt())
                        db.intakeLogDao().insertLog(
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
                    db.intakeLogDao().insertLog(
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

                AlarmEventLogger.log(
                    context = context,
                    eventType = AlarmEventLogger.TYPE_TAKEN,
                    medicationId = medicationId,
                    medicationName = medicationName,
                    scheduledTime = logTime,
                    details = "Ana ekran widget üzerinden ilacın alındığı onaylandı."
                )

                val manager = AppWidgetManager.getInstance(context)
                val widgetIds = manager.getAppWidgetIds(
                    ComponentName(context, MedicationWidgetProvider::class.java)
                )
                updateAllWidgetsSync(context, widgetIds)
            } catch (_: Throwable) {
            } finally {
                pendingResult.finish()
            }
        }
    }
}
