package com.example

import android.app.Application
import com.example.alarm.AlarmReceiver

class MedicationApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            AlarmReceiver.createNotificationChannel(this)
        } catch (_: Throwable) {
        }
    }
}
