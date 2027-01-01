package com.example.docappointments.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.view.LayoutInflater
import com.example.docappointments.data.AppointmentStore
import com.example.docappointments.databinding.DialogAppointmentFormBinding
import com.example.docappointments.databinding.DialogSyncSettingsBinding
import com.example.docappointments.model.DoctorAppointment
import com.example.docappointments.sync.SyncStatus
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.LocalDate
import java.time.LocalTime

object AppointmentDialogs {

    fun showAppointmentForm(
        context: Context,
        existing: DoctorAppointment? = null,
        onSave: (DoctorAppointment) -> Unit,
        onDelete: ((DoctorAppointment) -> Unit)? = null
    ) {
        val binding = DialogAppointmentFormBinding.inflate(LayoutInflater.from(context))

        val initialDate = existing?.let { DateTimeUtils.parseDate(it.date) } ?: LocalDate.now().plusDays(1)
        val initialTime = existing?.let { DateTimeUtils.parseTime(it.time) } ?: LocalTime.of(9, 30)

        binding.etDate.setText(DateTimeUtils.formatDate(initialDate))
        binding.etTime.setText(DateTimeUtils.formatTime(initialTime))
        binding.etPlace.setText(existing?.place.orEmpty())
        binding.etPatient.setText(existing?.patient.orEmpty())
        binding.etInstructions.setText(existing?.instructions.orEmpty())
        binding.etDoctor.setText(existing?.doctor.orEmpty())

        binding.cb24h.isChecked = existing?.notify24h ?: true
        binding.cb2h.isChecked = existing?.notify2h ?: true
        binding.cb30m.isChecked = existing?.notify30m ?: true
        binding.cbExact.isChecked = existing?.notifyExact ?: true

        binding.etDate.setOnClickListener {
            val current = DateTimeUtils.parseDate(binding.etDate.text.toString()) ?: initialDate
            DatePickerDialog(
                context,
                { _, year, month, day ->
                    val picked = LocalDate.of(year, month + 1, day)
                    binding.etDate.setText(DateTimeUtils.formatDate(picked))
                    binding.tilDate.error = null
                },
                current.year,
                current.monthValue - 1,
                current.dayOfMonth
            ).show()
        }

        binding.etTime.setOnClickListener {
            val current = DateTimeUtils.parseTime(binding.etTime.text.toString()) ?: initialTime
            TimePickerDialog(
                context,
                { _, hour, minute ->
                    val picked = LocalTime.of(hour, minute)
                    binding.etTime.setText(DateTimeUtils.formatTime(picked))
                    binding.tilTime.error = null
                },
                current.hour,
                current.minute,
                true
            ).show()
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "Add Appointment" else "Edit Appointment")
            .setView(binding.root)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)

        if (existing != null && onDelete != null) {
            builder.setNeutralButton("Delete") { _, _ -> onDelete(existing) }
        }

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val date = binding.etDate.text?.toString()?.trim().orEmpty()
                val time = binding.etTime.text?.toString()?.trim().orEmpty()
                val place = binding.etPlace.text?.toString()?.trim().orEmpty()
                val patient = binding.etPatient.text?.toString()?.trim().orEmpty()
                val instructions = binding.etInstructions.text?.toString()?.trim().orEmpty()
                val doctor = binding.etDoctor.text?.toString()?.trim().orEmpty()

                var valid = true
                if (DateTimeUtils.parseDate(date) == null) {
                    binding.tilDate.error = "Pick a valid date"
                    valid = false
                }
                if (DateTimeUtils.parseTime(time) == null) {
                    binding.tilTime.error = "Pick a valid time"
                    valid = false
                }
                if (patient.isEmpty()) {
                    binding.tilPatient.error = "Patient name is required"
                    valid = false
                } else {
                    binding.tilPatient.error = null
                }
                if (doctor.isEmpty()) {
                    binding.tilDoctor.error = "Doctor name is required"
                    valid = false
                } else {
                    binding.tilDoctor.error = null
                }
                if (place.isEmpty()) {
                    binding.tilPlace.error = "Clinic/place is required"
                    valid = false
                } else {
                    binding.tilPlace.error = null
                }

                if (!valid) return@setOnClickListener

                val updated = DoctorAppointment(
                    id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    date = date,
                    time = time,
                    place = place,
                    patient = patient,
                    instructions = instructions,
                    doctor = doctor,
                    notify24h = binding.cb24h.isChecked,
                    notify2h = binding.cb2h.isChecked,
                    notify30m = binding.cb30m.isChecked,
                    notifyExact = binding.cbExact.isChecked,
                    updatedAt = existing?.updatedAt ?: 0L,
                    isDeleted = false,
                    updatedByDeviceId = existing?.updatedByDeviceId.orEmpty()
                )
                onSave(updated)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun showDeleteConfirm(
        context: Context,
        appointment: DoctorAppointment,
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(context)
            .setTitle("Delete appointment?")
            .setMessage(
                "Remove ${appointment.patient}'s appointment with ${appointment.doctor} " +
                    "on ${DateTimeUtils.formatDisplayDate(appointment.date)} at " +
                    "${DateTimeUtils.formatDisplayTime(appointment.time)}?\n\n" +
                    "The deletion will automatically sync to other devices on the same Wi-Fi."
            )
            .setPositiveButton("Delete") { _, _ -> onConfirm() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSyncSettings(
        context: Context,
        store: AppointmentStore,
        status: SyncStatus,
        onSave: (enabled: Boolean, pin: String) -> Unit,
        onSyncNow: () -> Unit
    ) {
        val binding = DialogSyncSettingsBinding.inflate(LayoutInflater.from(context))
        binding.switchSyncEnabled.isChecked = store.isLanSyncEnabled
        binding.etHouseholdPin.setText(store.householdPin)
        binding.tvDeviceId.text = "Device ID: ${store.deviceId.take(8)}"
        binding.tvSyncDetails.text = buildString {
            appendLine("Status: ${status.statusText}")
            appendLine("Wi-Fi connected: ${if (status.isOnWifi) "Yes" else "No"}")
            appendLine("Discovered peers: ${status.peerCount}")
            append("Last sync: ${DateTimeUtils.formatSyncTimestamp(status.lastSyncEpochMs)}")
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Local Wi-Fi Sync Settings")
            .setView(binding.root)
            .setPositiveButton("Save", null)
            .setNeutralButton("Sync Now") { _, _ -> onSyncNow() }
            .setNegativeButton("Close", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = binding.etHouseholdPin.text?.toString()?.trim().orEmpty()
                if (binding.switchSyncEnabled.isChecked && pin.length < 4) {
                    binding.tilHouseholdPin.error = "Use at least 4 characters"
                    return@setOnClickListener
                }
                binding.tilHouseholdPin.error = null
                onSave(binding.switchSyncEnabled.isChecked, pin)
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
