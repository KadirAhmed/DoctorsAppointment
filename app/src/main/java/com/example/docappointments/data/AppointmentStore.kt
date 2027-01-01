package com.example.docappointments.data

import android.content.Context
import com.example.docappointments.model.DoctorAppointment
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Lightweight local persistence using SharedPreferences (no Room, no Firebase, no cloud).
 * Supports conflict-free multi-user merging via updatedAt timestamps and tombstones.
 */
class AppointmentStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val deviceId: String by lazy {
        prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }

    var isLanSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()
        }

    var householdPin: String
        get() = prefs.getString(KEY_HOUSEHOLD_PIN, DEFAULT_HOUSEHOLD_PIN) ?: DEFAULT_HOUSEHOLD_PIN
        set(value) {
            prefs.edit().putString(KEY_HOUSEHOLD_PIN, value.trim()).apply()
        }

    var isNotificationPinned: Boolean
        get() = prefs.getBoolean(KEY_PIN_NOTIFICATION, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PIN_NOTIFICATION, value).apply()
        }

    var preferTableView: Boolean
        get() = prefs.getBoolean(KEY_PREFER_TABLE_VIEW, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PREFER_TABLE_VIEW, value).apply()
        }

    var lastSyncTimeMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC_MS, value).apply()
        }

    @Synchronized
    fun getScheduledAlarmIds(): Set<String> =
        prefs.getStringSet(KEY_SCHEDULED_ALARM_IDS, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun setScheduledAlarmIds(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_SCHEDULED_ALARM_IDS, ids).apply()
    }

    @Synchronized
    fun loadAllIncludingDeleted(): List<DoctorAppointment> {
        val raw = prefs.getString(KEY_APPOINTMENTS_JSON, "[]") ?: "[]"
        return runCatching { fromJson(raw) }.getOrDefault(emptyList())
    }

    @Synchronized
    fun loadVisibleAppointments(): List<DoctorAppointment> =
        loadAllIncludingDeleted()
            .filter { !it.isDeleted }
            .sortedWith(compareBy({ it.date }, { it.time }, { it.patient.lowercase() }))

    @Synchronized
    fun upsertLocal(appointment: DoctorAppointment): List<DoctorAppointment> {
        val stamped = appointment.copy(
            updatedAt = System.currentTimeMillis(),
            isDeleted = false,
            updatedByDeviceId = deviceId
        )
        return mergeAndSave(listOf(stamped)).second
    }

    @Synchronized
    fun softDeleteLocal(id: String): List<DoctorAppointment>? {
        val existing = loadAllIncludingDeleted().find { it.id == id } ?: return null
        val tombstone = existing.copy(
            isDeleted = true,
            updatedAt = System.currentTimeMillis(),
            updatedByDeviceId = deviceId
        )
        return mergeAndSave(listOf(tombstone)).second
    }

    /**
     * Merges incoming peer records using last-write-wins:
     * highest updatedAt wins, with updatedByDeviceId as deterministic tie-breaker.
     *
     * @return Pair(didChange, mergedFullList)
     */
    @Synchronized
    fun mergeAndSave(incoming: List<DoctorAppointment>): Pair<Boolean, List<DoctorAppointment>> {
        val current = loadAllIncludingDeleted()
        val currentById = current.associateBy { it.id }

        val merged = (current + incoming)
            .groupBy { it.id }
            .values
            .map { versions ->
                versions.maxWith(
                    compareBy<DoctorAppointment> { it.updatedAt }
                        .thenBy { it.updatedByDeviceId }
                )
            }

        val changed = merged.size != current.size || merged.any { currentById[it.id] != it }
        if (changed) {
            prefs.edit().putString(KEY_APPOINTMENTS_JSON, toJson(merged)).apply()
        }
        return changed to merged
    }

    companion object {
        private const val PREFS_NAME = "doctor_appointments_prefs"
        private const val KEY_APPOINTMENTS_JSON = "appointments_json"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SYNC_ENABLED = "lan_sync_enabled"
        private const val KEY_HOUSEHOLD_PIN = "household_pin"
        private const val KEY_PIN_NOTIFICATION = "pin_notification"
        private const val KEY_PREFER_TABLE_VIEW = "prefer_table_view"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val KEY_SCHEDULED_ALARM_IDS = "scheduled_alarm_ids"

        const val DEFAULT_HOUSEHOLD_PIN = "123456"

        fun toJson(list: List<DoctorAppointment>): String {
            val arr = JSONArray()
            for (item in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("date", item.date)
                        put("time", item.time)
                        put("place", item.place)
                        put("patient", item.patient)
                        put("instructions", item.instructions)
                        put("doctor", item.doctor)
                        put("notify24h", item.notify24h)
                        put("notify2h", item.notify2h)
                        put("notify30m", item.notify30m)
                        put("notifyExact", item.notifyExact)
                        put("updatedAt", item.updatedAt)
                        put("isDeleted", item.isDeleted)
                        put("updatedByDeviceId", item.updatedByDeviceId)
                    }
                )
            }
            return arr.toString()
        }

        fun fromJson(json: String): List<DoctorAppointment> {
            val arr = JSONArray(json)
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id", "")
                    if (id.isNotBlank()) {
                        add(
                            DoctorAppointment(
                                id = id,
                                date = o.optString("date", ""),
                                time = o.optString("time", ""),
                                place = o.optString("place", ""),
                                patient = o.optString("patient", ""),
                                instructions = o.optString("instructions", ""),
                                doctor = o.optString("doctor", ""),
                                notify24h = o.optBoolean("notify24h", true),
                                notify2h = o.optBoolean("notify2h", true),
                                notify30m = o.optBoolean("notify30m", true),
                                notifyExact = o.optBoolean("notifyExact", true),
                                updatedAt = o.optLong("updatedAt", 0L),
                                isDeleted = o.optBoolean("isDeleted", false),
                                updatedByDeviceId = o.optString("updatedByDeviceId", "")
                            )
                        )
                    }
                }
            }
        }
    }
}
