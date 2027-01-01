package com.example.docappointments

import android.app.Application
import com.example.docappointments.data.AppointmentStore
import com.example.docappointments.model.DoctorAppointment
import com.example.docappointments.notifications.AppointmentNotificationManager
import com.example.docappointments.sync.AppointmentLanSyncManager
import com.example.docappointments.sync.LanSyncWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DocAppointmentsApp : Application() {

    lateinit var store: AppointmentStore
        private set
    lateinit var notifications: AppointmentNotificationManager
        private set
    lateinit var syncManager: AppointmentLanSyncManager
        private set

    private val _appointments = MutableStateFlow<List<DoctorAppointment>>(emptyList())
    val appointments: StateFlow<List<DoctorAppointment>> = _appointments.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        store = AppointmentStore(this)
        notifications = AppointmentNotificationManager(this, store)
        notifications.createChannels()

        syncManager = AppointmentLanSyncManager(
            context = this,
            store = store,
            onDataChanged = { notifyDataUpdated() }
        )

        notifyDataUpdated()
        syncManager.registerWifiWatcher()
        LanSyncWorker.schedulePeriodic(this)
    }

    fun notifyDataUpdated() {
        val visible = store.loadVisibleAppointments()
        _appointments.value = visible
        notifications.syncAllNotifications(visible)
    }
}
