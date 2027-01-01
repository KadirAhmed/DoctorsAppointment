package com.example.docappointments

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.docappointments.databinding.ActivityMainBinding
import com.example.docappointments.export.AppointmentExcelExporter
import com.example.docappointments.export.FileShareHelper
import com.example.docappointments.model.DoctorAppointment
import com.example.docappointments.sync.SyncStatus
import com.example.docappointments.ui.AppointmentCardAdapter
import com.example.docappointments.ui.AppointmentDialogs
import com.example.docappointments.ui.DateTimeUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: DocAppointmentsApp
    private lateinit var cardAdapter: AppointmentCardAdapter

    private var allAppointments: List<DoctorAppointment> = emptyList()
    private var currentStatus: SyncStatus = SyncStatus()
    private var searchQuery: String = ""
    private var activeFilter: FilterMode = FilterMode.ALL

    private enum class FilterMode { ALL, UPCOMING, TODAY, PAST }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                app.notifications.syncAllNotifications(app.store.loadVisibleAppointments())
            } else {
                Toast.makeText(
                    this,
                    "Notification permission is needed for appointment reminders.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val legacyStoragePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                downloadExcelToDownloads()
            } else {
                Toast.makeText(
                    this,
                    "Storage permission denied. Use 'Save As...' or 'Share Current Schedule' instead.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val createExcelDocumentLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument(AppointmentExcelExporter.MIME_XLSX)
        ) { uri ->
            if (uri == null) return@registerForActivityResult
            val snapshot = app.store.loadVisibleAppointments()
            Thread {
                try {
                    AppointmentExcelExporter.writeToUri(this, uri, snapshot)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Snackbar.make(binding.root, "Excel file saved", Snackbar.LENGTH_LONG)
                            .setAnchorView(binding.fabAdd)
                            .setAction("Share") {
                                FileShareHelper.shareFile(
                                    context = this,
                                    uri = uri,
                                    mimeType = AppointmentExcelExporter.MIME_XLSX,
                                    chooserTitle = "Share Doctor Appointments"
                                )
                            }
                            .show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

    private val pickFileToShareLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                FileShareHelper.sharePickedFile(this, uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as DocAppointmentsApp
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        setupViews()
        observeState()
        requestNotificationPermissionIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        app.syncManager.onForegroundStarted()
    }

    override fun onStop() {
        app.syncManager.onForegroundStopped()
        super.onStop()
    }

    private fun setupViews() {
        cardAdapter = AppointmentCardAdapter(
            onEdit = { openEditDialog(it) },
            onDelete = { confirmDelete(it) }
        )
        binding.rvCards.layoutManager = LinearLayoutManager(this)
        binding.rvCards.adapter = cardAdapter

        // Search input
        binding.etSearch.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty()
            renderFilteredAppointments()
        }

        // Filter chips
        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chipUpcoming -> FilterMode.UPCOMING
                R.id.chipToday -> FilterMode.TODAY
                R.id.chipPast -> FilterMode.PAST
                else -> FilterMode.ALL
            }
            renderFilteredAppointments()
        }

        // Toggle between 6-column Table View and Card View
        val initialToggleId = if (app.store.preferTableView) R.id.btnTableView else R.id.btnCardView
        binding.toggleViewMode.check(initialToggleId)
        applyViewMode(app.store.preferTableView)

        binding.toggleViewMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isTable = checkedId == R.id.btnTableView
            app.store.preferTableView = isTable
            applyViewMode(isTable)
        }

        // Sync status bar opens Sync Settings
        binding.syncStatusBar.setOnClickListener { openSyncSettingsDialog() }

        // FAB to add new appointment
        binding.fabAdd.setOnClickListener { openAddDialog() }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.appointments.collect { items ->
                        allAppointments = items
                        renderFilteredAppointments()
                    }
                }
                launch {
                    app.syncManager.status.collect { status ->
                        currentStatus = status
                        renderSyncBanner(status)
                    }
                }
            }
        }
    }

    private fun applyViewMode(showTable: Boolean) {
        if (showTable) {
            binding.tableContainer.visibility = View.VISIBLE
            binding.rvCards.visibility = View.GONE
        } else {
            binding.tableContainer.visibility = View.GONE
            binding.rvCards.visibility = View.VISIBLE
        }
        updateEmptyState(getFilteredList().isEmpty())
    }

    private fun getFilteredList(): List<DoctorAppointment> =
        allAppointments.filter { appt ->
            val filterMatch = when (activeFilter) {
                FilterMode.ALL -> true
                FilterMode.UPCOMING -> DateTimeUtils.isUpcoming(appt)
                FilterMode.TODAY -> DateTimeUtils.isToday(appt)
                FilterMode.PAST -> DateTimeUtils.isPast(appt)
            }
            filterMatch && appt.matchesQuery(searchQuery)
        }

    private fun renderFilteredAppointments() {
        val filtered = getFilteredList()
        cardAdapter.submitList(filtered)
        rebuildTable(filtered)
        updateEmptyState(filtered.isEmpty())
    }

    private fun updateEmptyState(isEmpty: Boolean) {
        binding.emptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            binding.tvEmptyMessage.text = if (allAppointments.isEmpty()) {
                getString(R.string.empty_no_appointments)
            } else {
                getString(R.string.empty_no_matches)
            }
        }
    }

    private fun rebuildTable(items: List<DoctorAppointment>) {
        val table = binding.tableAppointments
        table.removeAllViews()

        // 6-column Header row: Date | Time | Place | Patient | Instructions | Doctor
        val headers = listOf("Date", "Time", "Place", "Patient", "Instructions", "Doctor")
        val minWidthsDp = listOf(104, 72, 132, 118, 176, 128)

        val headerRow = TableRow(this).apply {
            setBackgroundResource(R.drawable.bg_table_header)
        }
        headers.forEachIndexed { idx, label ->
            headerRow.addView(createHeaderCell(label, dpToPx(minWidthsDp[idx])))
        }
        table.addView(headerRow)

        items.forEachIndexed { index, appt ->
            val rowBgColor = if (index % 2 == 0) R.color.surface_card else R.color.table_zebra
            val row = TableRow(this).apply {
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, rowBgColor))
                isClickable = true
                isFocusable = true
                setOnClickListener { openEditDialog(appt) }
                setOnLongClickListener {
                    confirmDelete(appt)
                    true
                }
            }

            val values = listOf(
                appt.date,
                appt.time,
                appt.place,
                appt.patient,
                appt.instructions.ifBlank { "—" },
                appt.doctor
            )
            values.forEachIndexed { colIdx, text ->
                row.addView(createBodyCell(text, dpToPx(minWidthsDp[colIdx]), colIdx == 0 || colIdx == 1))
            }
            table.addView(row)
        }
    }

    private fun createHeaderCell(label: String, minWidthPx: Int): TextView =
        TextView(this).apply {
            text = label
            minWidth = minWidthPx
            setPadding(dpToPx(10), dpToPx(10), dpToPx(10), dpToPx(10))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
            setTypeface(typeface, Typeface.BOLD)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_table_header)
        }

    private fun createBodyCell(value: String, minWidthPx: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            minWidth = minWidthPx
            maxWidth = if (minWidthPx >= dpToPx(160)) dpToPx(260) else dpToPx(180)
            setPadding(dpToPx(10), dpToPx(10), dpToPx(10), dpToPx(10))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 13f
            if (bold) setTypeface(typeface, Typeface.BOLD)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_table_cell)
        }

    private fun renderSyncBanner(status: SyncStatus) {
        val lastSync = if (status.lastSyncEpochMs > 0L) {
            " · Last: ${DateTimeUtils.formatSyncTimestamp(status.lastSyncEpochMs)}"
        } else {
            ""
        }
        binding.tvSyncStatus.text = "Wi-Fi Sync: ${status.statusText}$lastSync"
        val tint = when {
            !status.isEnabled -> R.color.sync_disabled
            status.peerCount > 0 -> R.color.sync_connected
            status.isOnWifi -> R.color.sync_searching
            else -> R.color.sync_offline
        }
        binding.ivSyncIcon.imageTintList = ContextCompat.getColorStateList(this, tint)
    }

    private fun openAddDialog() {
        AppointmentDialogs.showAppointmentForm(
            context = this,
            onSave = { appt ->
                app.store.upsertLocal(appt)
                app.notifyDataUpdated()
                app.syncManager.pushUpdatesToAllPeers()
                Toast.makeText(this, "Appointment saved & queued for Wi-Fi sync", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun openEditDialog(existing: DoctorAppointment) {
        AppointmentDialogs.showAppointmentForm(
            context = this,
            existing = existing,
            onSave = { updated ->
                app.store.upsertLocal(updated)
                app.notifyDataUpdated()
                app.syncManager.pushUpdatesToAllPeers()
                Toast.makeText(this, "Appointment updated", Toast.LENGTH_SHORT).show()
            },
            onDelete = { toDelete -> confirmDelete(toDelete) }
        )
    }

    private fun confirmDelete(appt: DoctorAppointment) {
        AppointmentDialogs.showDeleteConfirm(this, appt) {
            app.store.softDeleteLocal(appt.id)
            app.notifyDataUpdated()
            app.syncManager.pushUpdatesToAllPeers()
            Toast.makeText(this, "Appointment deleted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSyncSettingsDialog() {
        AppointmentDialogs.showSyncSettings(
            context = this,
            store = app.store,
            status = currentStatus,
            onSave = { enabled, pin ->
                app.store.isLanSyncEnabled = enabled
                app.store.householdPin = pin
                app.syncManager.refreshFromSettings()
                app.notifications.updatePinnedSummary(app.store.loadVisibleAppointments())
                Toast.makeText(this, "Wi-Fi sync settings saved", Toast.LENGTH_SHORT).show()
            },
            onSyncNow = {
                app.syncManager.refreshFromSettings()
                Toast.makeText(this, "Searching same Wi-Fi network for peers…", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun ensurePermissionAndDownloadExcel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            downloadExcelToDownloads()
        } else {
            val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
                downloadExcelToDownloads()
            } else {
                legacyStoragePermLauncher.launch(perm)
            }
        }
    }

    private fun downloadExcelToDownloads() {
        val snapshot = app.store.loadVisibleAppointments()
        Toast.makeText(this, "Generating Excel workbook…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val result = AppointmentExcelExporter.saveToDownloads(this, snapshot)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Snackbar.make(binding.root, "Saved: ${result.displayLocation}", Snackbar.LENGTH_LONG)
                        .setAnchorView(binding.fabAdd)
                        .setAction("Share") {
                            FileShareHelper.shareFile(
                                context = this,
                                uri = result.uri,
                                mimeType = result.mimeType,
                                chooserTitle = "Share ${result.fileName}",
                                subject = "Doctor Appointments Schedule"
                            )
                        }
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun shareCurrentExcel() {
        val snapshot = app.store.loadVisibleAppointments()
        Toast.makeText(this, "Preparing Excel file…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val result = AppointmentExcelExporter.exportToCache(this, snapshot)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    FileShareHelper.shareFile(
                        context = this,
                        uri = result.uri,
                        mimeType = result.mimeType,
                        chooserTitle = "Share Doctor Appointments (.xlsx)",
                        subject = "Doctor Appointments Schedule"
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showFileSharingMenu() {
        val options = arrayOf(
            "Download Excel (.xlsx) to Downloads",
            "Share Current Schedule (.xlsx)",
            "Save As... (Choose Folder / Drive)",
            "Manage & Share Saved Exports",
            "Pick Any File from Device to Share"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Export & Share Files")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> ensurePermissionAndDownloadExcel()
                    1 -> shareCurrentExcel()
                    2 -> createExcelDocumentLauncher.launch(AppointmentExcelExporter.buildFileName())
                    3 -> showSavedExportsDialog()
                    4 -> pickFileToShareLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun showSavedExportsDialog() {
        val exports = FileShareHelper.listSavedExports(this)
        if (exports.isEmpty()) {
            Toast.makeText(
                this,
                "No saved Excel exports yet. Tap 'Download Excel (.xlsx)' first.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val dateFmt = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
        val labels = exports.map { item ->
            "${item.name}\n${FileShareHelper.formatFileSize(item.sizeBytes)} • ${dateFmt.format(Date(item.modifiedMillis))}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Saved Excel Exports (${exports.size})")
            .setItems(labels) { _, index ->
                showSingleExportActions(exports[index])
            }
            .setNeutralButton("Share All") { _, _ ->
                FileShareHelper.shareMultipleFiles(
                    context = this,
                    uris = exports.map { it.uri },
                    mimeType = AppointmentExcelExporter.MIME_XLSX,
                    chooserTitle = "Share All Excel Exports"
                )
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSingleExportActions(item: FileShareHelper.ExportedFileItem) {
        val actions = arrayOf("Share", "Open", "Delete")
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> FileShareHelper.shareFile(
                        context = this,
                        uri = item.uri,
                        mimeType = item.mimeType,
                        chooserTitle = "Share ${item.name}",
                        subject = item.name
                    )
                    1 -> FileShareHelper.openFile(this, item.uri, item.mimeType)
                    2 -> {
                        val deleted = FileShareHelper.deleteExport(this, item)
                        val msg = if (deleted) "Deleted ${item.name}" else "Could not delete ${item.name}"
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun loadSampleAppointments() {
        val today = LocalDate.now()
        val samples = listOf(
            DoctorAppointment(
                date = DateTimeUtils.formatDate(today.plusDays(1)),
                time = "09:30",
                place = "City Medical Centre",
                patient = "Alex",
                instructions = "Bring Medicare card & previous blood test report",
                doctor = "Dr. Patel",
                updatedByDeviceId = app.store.deviceId
            ),
            DoctorAppointment(
                date = DateTimeUtils.formatDate(today.plusDays(4)),
                time = "14:15",
                place = "Westside Imaging",
                patient = "Sam",
                instructions = "Fasting 4 hours prior; drink water only",
                doctor = "Dr. Nguyen",
                updatedByDeviceId = app.store.deviceId
            )
        )
        samples.forEach { app.store.upsertLocal(it) }
        app.notifyDataUpdated()
        app.syncManager.pushUpdatesToAllPeers()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        updatePinMenuItem(menu.findItem(R.id.action_pin_notification))
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        updatePinMenuItem(menu.findItem(R.id.action_pin_notification))
        return super.onPrepareOptionsMenu(menu)
    }

    private fun updatePinMenuItem(item: MenuItem?) {
        item ?: return
        val pinned = app.store.isNotificationPinned
        item.isChecked = pinned
        item.setIcon(if (pinned) R.drawable.ic_pin else R.drawable.ic_pin_outline)
        item.title = if (pinned) getString(R.string.action_unpin_summary) else getString(R.string.action_pin_summary)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_pin_notification -> {
            val newState = !app.store.isNotificationPinned
            app.store.isNotificationPinned = newState
            app.notifications.updatePinnedSummary(app.store.loadVisibleAppointments())
            invalidateOptionsMenu()
            Toast.makeText(
                this,
                if (newState) "Pinned expandable notification enabled" else "Pinned notification hidden",
                Toast.LENGTH_SHORT
            ).show()
            true
        }
        R.id.action_sync_now -> {
            app.syncManager.refreshFromSettings()
            Toast.makeText(this, "Checking same Wi-Fi network for peers…", Toast.LENGTH_SHORT).show()
            true
        }
        R.id.action_share_files -> {
            showFileSharingMenu()
            true
        }
        R.id.action_download_excel -> {
            ensurePermissionAndDownloadExcel()
            true
        }
        R.id.action_sync_settings -> {
            openSyncSettingsDialog()
            true
        }
        R.id.action_load_samples -> {
            MaterialAlertDialogBuilder(this)
                .setTitle("Load sample rows?")
                .setMessage("Add 2 example appointments to preview the 6-column table and card view?")
                .setPositiveButton("Add") { _, _ -> loadSampleAppointments() }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
