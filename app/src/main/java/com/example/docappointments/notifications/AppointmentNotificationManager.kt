package com.example.docappointments.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.docappointments.MainActivity
import com.example.docappointments.R
import com.example.docappointments.data.AppointmentStore
import com.example.docappointments.model.DoctorAppointment
import com.example.docappointments.ui.DateTimeUtils

class AppointmentNotificationManager(
    private val context: Context,
    private val store: AppointmentStore
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    data class ReminderSlot(
        val slotIndex: Int,
        val offsetMillis: Long,
        val label: String,
        val enabled: (DoctorAppointment) -> Boolean
    )

    private val reminderSlots = listOf(
        ReminderSlot(0, 24L * 60L * 60L * 1000L, "In 24 hours") { it.notify24h },
        ReminderSlot(1, 2L * 60L * 60L * 1000L, "In 2 hours") { it.notify2h },
        ReminderSlot(2, 30L * 60L * 1000L, "In 30 minutes") { it.notify30m },
        ReminderSlot(3, 0L, "Appointment now") { it.notifyExact }
    )

    fun createChannels() {
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS,
            context.getString(R.string.channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.channel_alerts_desc)
            enableVibration(true)
        }

        val pinnedChannel = NotificationChannel(
            CHANNEL_PINNED,
            context.getString(R.string.channel_pinned_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_pinned_desc)
            setShowBadge(false)
        }

        notificationManager.createNotificationChannel(alertChannel)
        notificationManager.createNotificationChannel(pinnedChannel)
    }

    fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /**
     * Cancels stale alarms (including appointments deleted locally or via Wi-Fi sync),
     * schedules all future reminders (24h, 2h, 30m, exact time), and refreshes the pinned summary.
     */
    fun syncAllNotifications(visibleAppointments: List<DoctorAppointment>) {
        val previousIds = store.getScheduledAlarmIds()
        previousIds.forEach { cancelAlarmsForId(it) }

        val now = System.currentTimeMillis()
        val newlyScheduledIds = mutableSetOf<String>()

        for (appt in visibleAppointments) {
            val apptEpoch = DateTimeUtils.toEpochMillis(appt.date, appt.time) ?: continue
            if (apptEpoch < now) continue

            var scheduledAny = false
            for (slot in reminderSlots) {
                if (!slot.enabled(appt)) continue
                val triggerAt = apptEpoch - slot.offsetMillis
                if (triggerAt <= now + 1_000L) continue

                scheduleAlarm(appt, slot, triggerAt)
                scheduledAny = true
            }
            if (scheduledAny) {
                newlyScheduledIds.add(appt.id)
            }
        }

        store.setScheduledAlarmIds(newlyScheduledIds)
        updatePinnedSummary(visibleAppointments)
    }

    fun cancelAlarmsForId(appointmentId: String) {
        for (slot in reminderSlots) {
            val intent = Intent(context, AppointmentAlarmReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                requestCodeFor(appointmentId, slot.slotIndex),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                alarmManager.cancel(pi)
                pi.cancel()
            }
        }
    }

    private fun scheduleAlarm(
        appt: DoctorAppointment,
        slot: ReminderSlot,
        triggerAtMillis: Long
    ) {
        val intent = Intent(context, AppointmentAlarmReceiver::class.java).apply {
            putExtra(EXTRA_APPOINTMENT_ID, appt.id)
            putExtra(EXTRA_REMINDER_LABEL, slot.label)
            putExtra(EXTRA_SLOT_INDEX, slot.slotIndex)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCodeFor(appt.id, slot.slotIndex),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val canScheduleExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        runCatching {
            if (canScheduleExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pi
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pi
                )
            }
        }
    }

    fun showAppointmentAlert(appt: DoctorAppointment, reminderLabel: String, slotIndex: Int) {
        if (!hasNotificationPermission()) return

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val docClean = appt.doctor.removePrefix("Dr. ").removePrefix("Dr ")
        val title = "$reminderLabel: ${appt.patient} with Dr. $docClean"
        val summary = "${DateTimeUtils.formatDisplayDate(appt.date)} at ${DateTimeUtils.formatDisplayTime(appt.time)} · ${appt.place}"
        val expanded = buildString {
            appendLine(summary)
            appendLine("Patient: ${appt.patient}")
            appendLine("Doctor: ${appt.doctor}")
            if (appt.instructions.isNotBlank()) {
                append("Instructions: ${appt.instructions}")
            }
        }.trim()

        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context)
                .notify(requestCodeFor(appt.id, slotIndex), notification)
        }
    }

    /**
     * Expandable pinned summary notification reflecting current upcoming appointments.
     */
    fun updatePinnedSummary(visibleAppointments: List<DoctorAppointment>) {
        val compat = NotificationManagerCompat.from(context)
        if (!store.isNotificationPinned || !hasNotificationPermission()) {
            compat.cancel(PINNED_NOTIFICATION_ID)
            return
        }

        val upcoming = visibleAppointments.filter { DateTimeUtils.isUpcoming(it) }
        val openIntent = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (upcoming.size) {
            0 -> "No upcoming doctor appointments"
            1 -> "1 upcoming doctor appointment"
            else -> "${upcoming.size} upcoming doctor appointments"
        }

        val collapsedText = upcoming.firstOrNull()?.let { next ->
            "Next: ${DateTimeUtils.formatDisplayDate(next.date)} ${DateTimeUtils.formatDisplayTime(next.time)} · ${next.patient} (${next.place})"
        } ?: "Tap to add an appointment or sync on home Wi-Fi"

        val inboxStyle = NotificationCompat.InboxStyle().setBigContentTitle(title)
        if (upcoming.isEmpty()) {
            inboxStyle.addLine("All clear — no upcoming visits scheduled.")
        } else {
            upcoming.take(5).forEach { appt ->
                inboxStyle.addLine(
                    "${appt.date} ${appt.time} · ${appt.patient} · ${appt.doctor} (${appt.place})"
                )
            }
            if (upcoming.size > 5) {
                inboxStyle.setSummaryText("+${upcoming.size - 5} more upcoming")
            } else {
                val pinNote = if (store.isLanSyncEnabled) "Local Wi-Fi sync active" else "Offline mode"
                inboxStyle.setSummaryText(pinNote)
            }
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_PINNED)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(collapsedText)
            .setStyle(inboxStyle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openIntent)
            .build()

        runCatching { compat.notify(PINNED_NOTIFICATION_ID, notification) }
    }

    private fun requestCodeFor(id: String, slotIndex: Int): Int {
        val positiveBase = id.hashCode() and 0x1FFFFFFF
        return (positiveBase * 4 + (slotIndex and 0x3)) and 0x7FFFFFFF
    }

    companion object {
        const val CHANNEL_ALERTS = "appointment_alerts"
        const val CHANNEL_PINNED = "pinned_summary"
        const val PINNED_NOTIFICATION_ID = 9001

        const val EXTRA_APPOINTMENT_ID = "extra_appointment_id"
        const val EXTRA_REMINDER_LABEL = "extra_reminder_label"
        const val EXTRA_SLOT_INDEX = "extra_slot_index"
    }
}
