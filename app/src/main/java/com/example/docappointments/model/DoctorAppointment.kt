package com.example.docappointments.model

import java.util.UUID

/**
 * Six-column appointment record plus sync metadata for conflict-free local Wi-Fi merging.
 */
data class DoctorAppointment(
    val id: String = UUID.randomUUID().toString(),
    val date: String,           // yyyy-MM-dd
    val time: String,           // HH:mm (24-hour)
    val place: String,
    val patient: String,
    val instructions: String,
    val doctor: String,
    val notify24h: Boolean = true,
    val notify2h: Boolean = true,
    val notify30m: Boolean = true,
    val notifyExact: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(), // UTC epoch ms
    val isDeleted: Boolean = false,                   // Tombstone for delete propagation
    val updatedByDeviceId: String = ""
) {
    fun matchesQuery(query: String): Boolean {
        if (query.isBlank()) return true
        val q = query.trim().lowercase()
        return date.lowercase().contains(q) ||
            time.lowercase().contains(q) ||
            place.lowercase().contains(q) ||
            patient.lowercase().contains(q) ||
            instructions.lowercase().contains(q) ||
            doctor.lowercase().contains(q)
    }

    fun reminderSummary(): String {
        val labels = buildList {
            if (notify24h) add("24h")
            if (notify2h) add("2h")
            if (notify30m) add("30m")
            if (notifyExact) add("Exact")
        }
        return if (labels.isEmpty()) "No alerts" else labels.joinToString(" · ")
    }
}
