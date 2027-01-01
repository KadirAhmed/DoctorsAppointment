package com.example.docappointments.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.docappointments.R
import com.example.docappointments.databinding.ItemAppointmentCardBinding
import com.example.docappointments.model.DoctorAppointment

class AppointmentCardAdapter(
    private val onEdit: (DoctorAppointment) -> Unit,
    private val onDelete: (DoctorAppointment) -> Unit
) : ListAdapter<DoctorAppointment, AppointmentCardAdapter.VH>(DiffCallback) {

    class VH(val binding: ItemAppointmentCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemAppointmentCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val ctx = holder.itemView.context

        with(holder.binding) {
            tvDateTime.text = "${DateTimeUtils.formatDisplayDate(item.date)}  ·  ${DateTimeUtils.formatDisplayTime(item.time)}"
            tvDoctor.text = item.doctor
            tvPatient.text = item.patient
            tvPlace.text = item.place
            tvInstructions.text = item.instructions.ifBlank { "No special instructions" }
            tvReminders.text = item.reminderSummary()

            val isToday = DateTimeUtils.isToday(item)
            val isPast = DateTimeUtils.isPast(item)
            tvStatusBadge.text = when {
                isToday && !isPast -> "Today"
                isPast -> "Past"
                else -> "Upcoming"
            }
            val badgeColor = when {
                isToday && !isPast -> R.color.badge_today_bg
                isPast -> R.color.badge_past_bg
                else -> R.color.badge_upcoming_bg
            }
            tvStatusBadge.backgroundTintList = ContextCompat.getColorStateList(ctx, badgeColor)

            btnEdit.setOnClickListener { onEdit(item) }
            btnDelete.setOnClickListener { onDelete(item) }
            root.setOnClickListener { onEdit(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DoctorAppointment>() {
        override fun areItemsTheSame(oldItem: DoctorAppointment, newItem: DoctorAppointment): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: DoctorAppointment, newItem: DoctorAppointment): Boolean =
            oldItem == newItem
    }
}
