package com.example.data.repository

import android.app.NotificationManager
import android.content.Context
import com.example.alarm.AlarmScheduler
import com.example.data.PreferencesManager
import com.example.widget.MedicationWidgetProvider
import com.example.data.dao.AlarmEventLogDao
import com.example.data.dao.IntakeLogDao
import com.example.data.dao.MedicationDao
import com.example.data.model.AlarmEventLog
import com.example.data.model.IntakeLog
import com.example.data.model.Medication
import kotlinx.coroutines.flow.Flow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MedicationRepository(
    private val context: Context,
    private val medicationDao: MedicationDao,
    private val intakeLogDao: IntakeLogDao,
    private val alarmScheduler: AlarmScheduler,
    private val alarmEventLogDao: AlarmEventLogDao
) {
    private val prefs = PreferencesManager(context)
    val allMedications: Flow<List<Medication>> = medicationDao.getAllMedications()
    val activeMedications: Flow<List<Medication>> = medicationDao.getActiveMedications()
    val allLogs: Flow<List<IntakeLog>> = intakeLogDao.getAllLogs()
    val allAlarmLogs: Flow<List<AlarmEventLog>> = alarmEventLogDao.getAllAlarmLogs()

    suspend fun clearAlarmLogs() {
        alarmEventLogDao.clearAll()
    }

    fun getTodayLogsFlow(): Flow<List<IntakeLog>> {
        val todayStr = getTodayDateString()
        return intakeLogDao.getLogsForDate(todayStr)
    }

    suspend fun getMedicationById(id: Long): Medication? {
        return medicationDao.getMedicationById(id)
    }

    suspend fun insertOrUpdateMedication(medication: Medication): Long {
        if (medication.id != 0L) {
            medicationDao.getMedicationById(medication.id)?.let { existing ->
                alarmScheduler.cancelMedication(existing)
            }
        }
        val id = medicationDao.insertMedication(medication)
        val savedMed = if (medication.id == 0L) medication.copy(id = id) else medication

        // Update exact alarm schedule
        alarmScheduler.scheduleMedication(savedMed)
        MedicationWidgetProvider.updateAllWidgets(context)
        return id
    }

    suspend fun deleteMedication(medication: Medication) {
        alarmScheduler.cancelMedication(medication)
        alarmScheduler.cancelMedicationById(medication.id, medication.parseTimesList())
        medicationDao.deleteMedication(medication)
        intakeLogDao.deleteLogsForMedication(medication.id)

        // Clear pending due alarm if it belonged to this deleted medication
        if (prefs.pendingDueMedicationId == medication.id) {
            prefs.clearPendingDueAlarm()
        }
        if (com.example.alarm.AlarmPlaybackService.activeMedicationId == medication.id) {
            com.example.alarm.AlarmPlaybackService.stopAlarm(context)
        }

        // Cancel any active system notification
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(medication.id.toInt())
        MedicationWidgetProvider.updateAllWidgets(context)
    }

    suspend fun toggleMedicationActive(medication: Medication) {
        val updated = medication.copy(isActive = !medication.isActive)
        medicationDao.updateMedication(updated)
        if (updated.isActive) {
            alarmScheduler.scheduleMedication(updated)
        } else {
            alarmScheduler.cancelMedication(updated)
            if (com.example.alarm.AlarmPlaybackService.activeMedicationId == updated.id) {
                com.example.alarm.AlarmPlaybackService.stopAlarm(context)
            }
        }
        MedicationWidgetProvider.updateAllWidgets(context)
    }

    suspend fun markDoseTaken(
        medicationId: Long,
        medicationName: String,
        scheduledTime: String
    ): Long {
        val todayStr = getTodayDateString()
        alarmScheduler.cancelSnooze(medicationId)
        if (prefs.pendingDueMedicationId == medicationId) {
            prefs.clearPendingDueAlarm()
        }
        if (com.example.alarm.AlarmPlaybackService.activeMedicationId == medicationId) {
            com.example.alarm.AlarmPlaybackService.stopAlarm(context)
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(medicationId.toInt())
        nm?.cancel(888888)

        val log = IntakeLog(
            medicationId = medicationId,
            medicationName = medicationName,
            scheduledTime = scheduledTime,
            dateString = todayStr,
            takenTimestamp = System.currentTimeMillis(),
            isTaken = true
        )
        val result = intakeLogDao.insertLog(log)
        MedicationWidgetProvider.updateAllWidgets(context)
        return result
    }

    suspend fun unmarkDoseTaken(medicationId: Long, scheduledTime: String) {
        val todayStr = getTodayDateString()
        intakeLogDao.deleteLog(medicationId, scheduledTime, todayStr)
        MedicationWidgetProvider.updateAllWidgets(context)
    }

    suspend fun isDoseTaken(medicationId: Long, scheduledTime: String, dateString: String): Boolean {
        val log = intakeLogDao.getSpecificLog(medicationId, scheduledTime, dateString)
        return log?.isTaken == true
    }

    fun triggerTestAlarm(medication: Medication) {
        alarmScheduler.triggerImmediateTest(
            medicationId = medication.id,
            medicationName = medication.name,
            dosage = medication.dosage,
            mealTiming = medication.mealTiming,
            audioPath = medication.customAudioPath
        )
    }

    companion object {
        fun getTodayDateString(): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        }
    }
}
