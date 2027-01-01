package com.example.docappointments.ui

import com.example.docappointments.model.DoctorAppointment
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object DateTimeUtils {
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val displayDateFormatter = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy", Locale.getDefault())
    private val displayTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
    private val shortSyncFormatter = DateTimeFormatter.ofPattern("dd MMM, h:mm:ss a", Locale.getDefault())

    fun parseDate(dateStr: String): LocalDate? =
        runCatching { LocalDate.parse(dateStr.trim(), dateFormatter) }.getOrNull()

    fun parseTime(timeStr: String): LocalTime? =
        runCatching { LocalTime.parse(timeStr.trim(), timeFormatter) }.getOrNull()

    fun parseDateTime(dateStr: String, timeStr: String): LocalDateTime? {
        val d = parseDate(dateStr) ?: return null
        val t = parseTime(timeStr) ?: return null
        return LocalDateTime.of(d, t)
    }

    fun toEpochMillis(dateStr: String, timeStr: String): Long? {
        val dt = parseDateTime(dateStr, timeStr) ?: return null
        return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    fun formatDate(date: LocalDate): String = date.format(dateFormatter)

    fun formatTime(time: LocalTime): String = time.format(timeFormatter)

    fun formatDisplayDate(dateStr: String): String =
        parseDate(dateStr)?.format(displayDateFormatter) ?: dateStr

    fun formatDisplayTime(timeStr: String): String =
        parseTime(timeStr)?.format(displayTimeFormatter) ?: timeStr

    fun formatSyncTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "Never"
        return Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .format(shortSyncFormatter)
    }

    fun isToday(appointment: DoctorAppointment): Boolean =
        parseDate(appointment.date) == LocalDate.now()

    fun isPast(appointment: DoctorAppointment): Boolean {
        val epoch = toEpochMillis(appointment.date, appointment.time) ?: return false
        return epoch < System.currentTimeMillis()
    }

    fun isUpcoming(appointment: DoctorAppointment): Boolean {
        val epoch = toEpochMillis(appointment.date, appointment.time) ?: return false
        return epoch >= System.currentTimeMillis()
    }
}
