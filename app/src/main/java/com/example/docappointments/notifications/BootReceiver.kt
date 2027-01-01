package com.example.docappointments.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.docappointments.DocAppointmentsApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as DocAppointmentsApp
        app.notifications.syncAllNotifications(app.store.loadVisibleAppointments())
    }
}
