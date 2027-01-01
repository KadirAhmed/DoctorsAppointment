package com.example.docappointments.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.docappointments.DocAppointmentsApp

class AppointmentAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as DocAppointmentsApp
        val apptId = intent.getStringExtra(AppointmentNotificationManager.EXTRA_APPOINTMENT_ID) ?: return
        val label = intent.getStringExtra(AppointmentNotificationManager.EXTRA_REMINDER_LABEL) ?: "Reminder"
        val slotIndex = intent.getIntExtra(AppointmentNotificationManager.EXTRA_SLOT_INDEX, 3)

        // Verify the appointment still exists and wasn't soft-deleted locally or over Wi-Fi sync
        val appt = app.store.loadVisibleAppointments().find { it.id == apptId } ?: return
        app.notifications.showAppointmentAlert(appt, label, slotIndex)
        app.notifications.updatePinnedSummary(app.store.loadVisibleAppointments())
    }
}
